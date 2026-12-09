package com.example.multicamtracker.ui

import android.app.Application
import android.content.Context
import android.media.Image
import android.os.PowerManager
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.multicamtracker.camera.FrameSink
import com.example.multicamtracker.camera.LensRole
import com.example.multicamtracker.camera.LogicalCameraManager
import com.example.multicamtracker.camera.PhysicalFrameMeta
import com.example.multicamtracker.camera.StreamMode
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

class TrackerViewModel(application: Application) : AndroidViewModel(application), FrameSink {
    private val bridge = NativeTrackerBridge()
    private val yoloRunner = YoloOnnxRunner(application, bridge)
    private val cameraManager = LogicalCameraManager(application, this)
    private val powerManager = application.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val _telemetry = MutableStateFlow(TelemetrySnapshot())
    val telemetry: StateFlow<TelemetrySnapshot> = _telemetry.asStateFlow()

    private val _autoLensSwitch = MutableStateFlow(true)
    val autoLensSwitch: StateFlow<Boolean> = _autoLensSwitch.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private var pollJob: Job? = null
    private val uwFrameCounter = AtomicInteger(0)

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        bridge.setThermalStatus(status)
    }

    init {
        bridge.setThermalStatus(powerManager.currentThermalStatus)
        powerManager.addThermalStatusListener(thermalListener)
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

    private fun startTelemetryPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                val snap = bridge.pollTelemetry()
                _telemetry.value = snap

                if (_autoLensSwitch.value && snap.hasTarget && snap.recommendedMainLens != snap.activeMainLens) {
                    cameraManager.switchMainLens(snap.recommendedMainLens, force = false)
                }
                delay(33L) // ~30Hz HUD 갱신
            }
        }
    }

    override fun onFrameReady(
        role: LensRole,
        image: Image,
        meta: PhysicalFrameMeta?,
        capturedElapsedNs: Long
    ) {
        // 1) Rust 고속 칼만/NCC 보간 + FPS/메타데이터 갱신
        bridge.submitImage(role, image, meta, capturedElapsedNs)

        // 2) YOLOv8n ONNX 비동기 추론 투입 (Latest-Frame-Wins)
        val isDualFallback = cameraManager.currentStreamMode == StreamMode.DUAL_STREAM_FALLBACK
        val shouldRunYolo = when {
            isDualFallback && role == LensRole.ULTRA_WIDE -> true
            !isDualFallback && role != LensRole.ULTRA_WIDE -> true
            !isDualFallback && role == LensRole.ULTRA_WIDE -> (uwFrameCounter.incrementAndGet() % 4 == 0)
            else -> false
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
        cameraManager.stop()
        runCatching { powerManager.removeThermalStatusListener(thermalListener) }
        yoloRunner.close()
        bridge.close()
        super.onCleared()
    }
}
