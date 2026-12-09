package com.example.multicamtracker.ui

import android.app.Application
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.Image
import android.os.Environment
import android.os.PowerManager
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.multicamtracker.camera.FrameSink
import com.example.multicamtracker.camera.LensRole
import com.example.multicamtracker.camera.LogicalCameraManager
import com.example.multicamtracker.camera.PhysicalFrameMeta
import com.example.multicamtracker.camera.StreamMode
import com.example.multicamtracker.jni.ClassFilter
import com.example.multicamtracker.jni.CocoLabels
import com.example.multicamtracker.jni.NativeTrackerBridge
import com.example.multicamtracker.jni.TelemetrySnapshot
import com.example.multicamtracker.jni.YoloOnnxRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class TrackerViewModel(application: Application) : AndroidViewModel(application), FrameSink {
    private val bridge = NativeTrackerBridge()
    private val yoloRunner = YoloOnnxRunner(application, bridge)
    private val cameraManager = LogicalCameraManager(application, this)
    private val powerManager = application.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val sensorManager = application.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    private val _telemetry = MutableStateFlow(TelemetrySnapshot())
    val telemetry: StateFlow<TelemetrySnapshot> = _telemetry.asStateFlow()

    private val _autoLensSwitch = MutableStateFlow(true)
    val autoLensSwitch: StateFlow<Boolean> = _autoLensSwitch.asStateFlow()

    private val _classFilter = MutableStateFlow(ClassFilter.ALL)
    val classFilter: StateFlow<ClassFilter> = _classFilter.asStateFlow()

    private val _showRadar = MutableStateFlow(true)
    val showRadar: StateFlow<Boolean> = _showRadar.asStateFlow()

    private val _showLeadPoint = MutableStateFlow(true)
    val showLeadPoint: StateFlow<Boolean> = _showLeadPoint.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _recordedSamples = MutableStateFlow(0)
    val recordedSamples: StateFlow<Int> = _recordedSamples.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private var pollJob: Job? = null
    private val auxYoloCounter = AtomicInteger(0)
    private var csvWriter: BufferedWriter? = null
    private var currentCsvName: String? = null

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        bridge.setThermalStatus(status)
    }

    private val gyroListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
                bridge.setGyro(event.values[0], event.values[1], event.values[2])
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    init {
        bridge.setThermalStatus(powerManager.currentThermalStatus)
        powerManager.addThermalStatusListener(thermalListener)
        gyroSensor?.let {
            sensorManager.registerListener(gyroListener, it, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    fun onPreviewSurfaceReady(surface: Surface) {
        _errorMessage.value = null
        val rig = cameraManager.discoverLogicalRig()
        if (rig == null) {
            _errorMessage.value = "후면 Logical Multi-Camera를 지원하는 기기가 아닙니다."
            return
        }
        bridge.configureLens(rig.ultraWide)
        bridge.configureLens(rig.wide)
        rig.tele?.let { bridge.configureLens(it) }

        cameraManager.start(surface, LensRole.WIDE)
        startTelemetryPolling()
    }

    fun onPreviewSurfaceDestroyed() {
        pollJob?.cancel()
        pollJob = null
        stopRecordingInternal()
        cameraManager.stop()
    }

    fun onPreviewTapped(normX: Float, normY: Float) {
        bridge.setTargetTap(normX, normY)
    }

    fun clearTarget() {
        bridge.clearTarget()
    }

    fun setLensControl(auto: Boolean, manualRole: LensRole? = null) {
        _autoLensSwitch.value = auto
        if (!auto && manualRole != null) {
            cameraManager.switchMainLens(manualRole, force = true)
        }
    }

    fun setClassFilter(filter: ClassFilter) {
        _classFilter.value = filter
        bridge.setClassFilter(filter)
    }

    fun toggleRadar() {
        _showRadar.value = !_showRadar.value
    }

    fun toggleLeadPoint() {
        _showLeadPoint.value = !_showLeadPoint.value
    }

    fun toggleRecording() {
        if (_isRecording.value) {
            val savedName = currentCsvName
            val count = _recordedSamples.value
            stopRecordingInternal()
            _statusBanner.value = if (savedName != null) {
                "CSV 저장 완료: $savedName (${count}건)"
            } else {
                null
            }
        } else {
            startRecordingInternal()
        }
    }

    private fun startRecordingInternal() {
        runCatching {
            val baseDir = getApplication<Application>().getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
                ?: getApplication<Application>().filesDir
            val dir = File(baseDir, "MultiCamTracker").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val file = File(dir, "track_$stamp.csv")
            csvWriter = BufferedWriter(FileWriter(file)).apply {
                write("timestamp_ms,class,distance_m,depth_source,speed_mps,azimuth_deg,elevation_deg,confidence,active_lens,active_cams\n")
            }
            currentCsvName = file.name
            _recordedSamples.value = 0
            _isRecording.value = true
            _statusBanner.value = "추적 데이터 CSV 기록 중..."
        }.onFailure { e ->
            _errorMessage.value = "기록 파일 생성 실패: ${e.message}"
        }
    }

    private fun stopRecordingInternal() {
        runCatching {
            csvWriter?.flush()
            csvWriter?.close()
        }
        csvWriter = null
        _isRecording.value = false
    }

    private fun startTelemetryPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch(Dispatchers.Default) {
            var tick = 0
            while (isActive) {
                val snap = bridge.pollTelemetry()
                _telemetry.value = snap

                if (_isRecording.value && snap.hasTarget && tick % 3 == 0) {
                    runCatching {
                        csvWriter?.write(
                            String.format(
                                Locale.US,
                                "%d,%s,%.2f,%s,%.2f,%.2f,%.2f,%.2f,%s,%d\n",
                                System.currentTimeMillis(),
                                CocoLabels.nameFor(snap.targetClassId),
                                snap.distanceM,
                                snap.depthSource.label,
                                snap.speedMps,
                                snap.azimuthDeg,
                                snap.elevationDeg,
                                snap.confidence,
                                snap.activeMainLens.label,
                                snap.activeCamCount
                            )
                        )
                        _recordedSamples.value = _recordedSamples.value + 1
                    }
                }

                if (_autoLensSwitch.value && snap.hasTarget && snap.recommendedMainLens != snap.activeMainLens) {
                    cameraManager.switchMainLens(snap.recommendedMainLens, force = false)
                }
                tick++
                delay(33L)
            }
        }
    }

    override fun onFrameReady(
        role: LensRole,
        image: Image,
        meta: PhysicalFrameMeta?,
        capturedElapsedNs: Long
    ) {
        // 1) 3개 물리 카메라 프레임 모두 Rust 독립 칼만 + NCC + 3중 시차 융합으로 투입
        bridge.submitImage(role, image, meta, capturedElapsedNs)

        // 2) YOLOv8n 640x640 비동기 추론 투입 (활성 메인 렌즈 우선 + 보조 렌즈 교차 추론)
        val mode = cameraManager.currentStreamMode
        val mainRole = cameraManager.activeMainRole
        val shouldRunYolo = when (mode) {
            StreamMode.DUAL_STREAM_FALLBACK -> role == LensRole.ULTRA_WIDE
            StreamMode.ALL_THREE_TRIPLE, StreamMode.ALL_THREE_QUAD -> {
                if (role == mainRole) {
                    true
                } else {
                    auxYoloCounter.incrementAndGet() % 3 == 0
                }
            }
        }
        if (shouldRunYolo) {
            yoloRunner.trySubmitFrame(role, image, image.timestamp)
        }
    }

    override fun onStreamModeChanged(mode: StreamMode, activeMainRole: LensRole) {
        bridge.setStreamMode(mode, activeMainRole)
    }

    override fun onCameraError(message: String) {
        _errorMessage.value = message
    }

    override fun onCleared() {
        pollJob?.cancel()
        stopRecordingInternal()
        cameraManager.stop()
        runCatching { sensorManager.unregisterListener(gyroListener) }
        runCatching { powerManager.removeThermalStatusListener(thermalListener) }
        yoloRunner.close()
        bridge.close()
        super.onCleared()
    }
}
