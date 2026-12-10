package com.example.multicamtracker.ui

import android.app.Application
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.Image
import android.media.ToneGenerator
import android.net.Uri
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.VibratorManager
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.atan2

class TrackerViewModel(application: Application) : AndroidViewModel(application), FrameSink {
    private val bridge = NativeTrackerBridge()
    private val yoloRunner = YoloOnnxRunner(application, bridge)
    private val cameraManager = LogicalCameraManager(application, this)
    private val powerManager = application.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val sensorManager = application.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val accelSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val vibrator = (application.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    private val toneGen = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 85) }.getOrNull()

    private val _telemetry = MutableStateFlow(TelemetrySnapshot())
    val telemetry: StateFlow<TelemetrySnapshot> = _telemetry.asStateFlow()

    private val _autoLensSwitch = MutableStateFlow(true)
    val autoLensSwitch: StateFlow<Boolean> = _autoLensSwitch.asStateFlow()

    private val _classFilter = MutableStateFlow(ClassFilter.ALL)
    val classFilter: StateFlow<ClassFilter> = _classFilter.asStateFlow()

    private val _realityViewMode = MutableStateFlow(false)
    val realityViewMode: StateFlow<Boolean> = _realityViewMode.asStateFlow()

    private val _pipEnabled = MutableStateFlow(false)
    val pipEnabled: StateFlow<Boolean> = _pipEnabled.asStateFlow()

    private val _pipLensRole = MutableStateFlow(LensRole.ULTRA_WIDE)
    val pipLensRole: StateFlow<LensRole> = _pipLensRole.asStateFlow()

    private val _geofenceEnabled = MutableStateFlow(false)
    val geofenceEnabled: StateFlow<Boolean> = _geofenceEnabled.asStateFlow()

    private val _geofenceAlertText = MutableStateFlow<String?>(null)
    val geofenceAlertText: StateFlow<String?> = _geofenceAlertText.asStateFlow()

    private val _pitchRad = MutableStateFlow(0f)
    val pitchRad: StateFlow<Float> = _pitchRad.asStateFlow()

    private val _isVideoRecording = MutableStateFlow(false)
    val isVideoRecording: StateFlow<Boolean> = _isVideoRecording.asStateFlow()

    private val _lastRecordedVideoUri = MutableStateFlow<Uri?>(null)
    val lastRecordedVideoUri: StateFlow<Uri?> = _lastRecordedVideoUri.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private var pollJob: Job? = null
    private val auxYoloCounter = AtomicInteger(0)
    private var prevInsideBySlot = mutableMapOf<Int, Boolean>()
    private var lastAlertElapsedMs = 0L

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        bridge.setThermalStatus(status)
    }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> {
                    bridge.setGyro(event.values[0], event.values[1], event.values[2])
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    val pitch = atan2(event.values[2].toDouble(), event.values[1].toDouble()).toFloat()
                    _pitchRad.value = _pitchRad.value * 0.86f + pitch * 0.14f
                }
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    init {
        bridge.setThermalStatus(powerManager.currentThermalStatus)
        powerManager.addThermalStatusListener(thermalListener)
        gyroSensor?.let { sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME) }
        accelSensor?.let { sensorManager.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_UI) }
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
        cameraManager.stop()
    }

    fun onPipSurfaceReady(surface: Surface) {
        cameraManager.setPipSurface(surface)
    }

    fun onPipSurfaceDestroyed() {
        cameraManager.setPipSurface(null)
    }

    fun swapMainAndPip() {
        hapticClick()
        _autoLensSwitch.value = false
        cameraManager.swapMainAndPip()
    }

    fun onPreviewTapped(normX: Float, normY: Float) {
        hapticClick()
        bridge.setTargetTap(normX, normY)
    }

    fun clearTargets() {
        hapticClick()
        bridge.clearTarget()
        prevInsideBySlot.clear()
        _geofenceAlertText.value = null
    }

    fun setLensControl(auto: Boolean, manualRole: LensRole? = null) {
        hapticClick()
        _autoLensSwitch.value = auto
        if (!auto && manualRole != null) {
            cameraManager.switchMainLens(manualRole, force = true)
        }
    }

    fun cycleClassFilter() {
        hapticClick()
        val entries = ClassFilter.entries
        val next = entries[(entries.indexOf(_classFilter.value) + 1) % entries.size]
        _classFilter.value = next
        bridge.setClassFilter(next)
    }

    fun setRealityView(enabled: Boolean) {
        hapticClick()
        _realityViewMode.value = enabled
    }

    fun togglePip() {
        hapticClick()
        val next = !_pipEnabled.value
        _pipEnabled.value = next
        if (!next) {
            cameraManager.setPipSurface(null)
        }
    }

    fun toggleGeofence() {
        hapticClick()
        val next = !_geofenceEnabled.value
        _geofenceEnabled.value = next
        prevInsideBySlot.clear()
        if (!next) _geofenceAlertText.value = null
    }

    fun setVideoRecordingState(recording: Boolean, savedUri: Uri? = null, error: String? = null) {
        _isVideoRecording.value = recording
        if (error != null) {
            _errorMessage.value = error
        } else if (recording) {
            _lastRecordedVideoUri.value = null
            _statusBanner.value = "MP4 녹화 중"
        } else if (savedUri != null) {
            _lastRecordedVideoUri.value = savedUri
            _statusBanner.value = "갤러리에 저장되었어요"
        }
    }

    private fun hapticClick() {
        runCatching {
            vibrator?.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
        }
    }

    private fun startTelemetryPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                val snap = bridge.pollTelemetry()
                _telemetry.value = snap

                evaluateGeofence(snap)

                if (_autoLensSwitch.value && snap.hasTarget && snap.recommendedMainLens != snap.activeMainLens) {
                    cameraManager.switchMainLens(snap.recommendedMainLens, force = false)
                }
                delay(16L) // 60Hz 초저지연 HUD 갱신
            }
        }
    }

    private fun evaluateGeofence(snap: TelemetrySnapshot) {
        if (!_geofenceEnabled.value) return
        val now = SystemClock.elapsedRealtime()
        var triggeredMsg: String? = null

        if (snap.targets.isNotEmpty()) {
            for (t in snap.targets) {
                val inside = t.bbox.cx in 0.22f..0.78f && t.bbox.cy in 0.25f..0.75f
                val prev = prevInsideBySlot[t.slotId]
                prevInsideBySlot[t.slotId] = inside
                if (prev != null && prev != inside) {
                    val action = if (inside) "구역 침입" else "구역 이탈"
                    triggeredMsg = "#${t.slotId} ${CocoLabels.nameFor(t.classId)} $action"
                } else if (inside && _geofenceAlertText.value != null && now - lastAlertElapsedMs < 1800L) {
                    triggeredMsg = _geofenceAlertText.value
                }
            }
        } else {
            val intruded = snap.candidates.firstOrNull {
                it.bbox.cx in 0.22f..0.78f && it.bbox.cy in 0.25f..0.75f
            }
            if (intruded != null) {
                triggeredMsg = "${CocoLabels.nameFor(intruded.classId)} 구역 침입"
            }
        }

        if (triggeredMsg != null) {
            _geofenceAlertText.value = triggeredMsg
            if (now - lastAlertElapsedMs >= 1500L) {
                lastAlertElapsedMs = now
                runCatching { vibrator?.vibrate(VibrationEffect.createOneShot(160L, VibrationEffect.DEFAULT_AMPLITUDE)) }
                runCatching { toneGen?.startTone(ToneGenerator.TONE_PROP_BEEP2, 140) }
            }
        } else if (now - lastAlertElapsedMs > 1800L) {
            _geofenceAlertText.value = null
        }
    }

    override fun onFrameReady(
        role: LensRole,
        image: Image,
        meta: PhysicalFrameMeta?,
        capturedElapsedNs: Long
    ) {
        bridge.submitImage(role, image, meta, capturedElapsedNs)

        val mode = cameraManager.currentStreamMode
        val mainRole = cameraManager.activeMainRole
        val shouldRunYolo = when (mode) {
            StreamMode.DUAL_STREAM_FALLBACK -> role == LensRole.ULTRA_WIDE
            StreamMode.ALL_THREE_TRIPLE, StreamMode.ALL_THREE_QUAD -> {
                if (role == mainRole) true else (auxYoloCounter.incrementAndGet() % 5 == 0)
            }
        }
        if (shouldRunYolo) {
            yoloRunner.trySubmitFrame(role, image, image.timestamp)
        }
    }

    override fun onStreamModeChanged(mode: StreamMode, activeMainRole: LensRole, pipRole: LensRole) {
        bridge.setStreamMode(mode, activeMainRole)
        _pipLensRole.value = pipRole
    }

    override fun onCameraError(message: String) {
        _errorMessage.value = message
    }

    override fun onCleared() {
        pollJob?.cancel()
        cameraManager.stop()
        runCatching { sensorManager.unregisterListener(sensorListener) }
        runCatching { powerManager.removeThermalStatusListener(thermalListener) }
        runCatching { toneGen?.release() }
        yoloRunner.close()
        bridge.close()
        super.onCleared()
    }
}
