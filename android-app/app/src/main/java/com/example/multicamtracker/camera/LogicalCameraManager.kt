package com.example.multicamtracker.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

interface FrameSink {
    fun onFrameReady(
        role: LensRole,
        image: Image,
        meta: PhysicalFrameMeta?,
        capturedElapsedNs: Long
    )
    fun onStreamModeChanged(mode: StreamMode, activeMainRole: LensRole, pipRole: LensRole)
    fun onCameraError(message: String)
}

/**
 * 갤럭시 S25+ (Snapdragon 8 Elite) 3중 물리 카메라(UW 0.6x / Wide 1x / Tele 3x) 전용 매니저.
 * - UW(초광각)도 메인 프리뷰로 직접 선택 가능
 * - PIP(화면 속 화면) 보조 렌즈 실시간 프리뷰 동시 출력 지원
 * - 3개 물리 카메라 동시 오픈(4-스트림 -> 3-스트림 -> 2-스트림 안전 폴백)
 */
class LogicalCameraManager(
    context: Context,
    private val frameSink: FrameSink
) {
    companion object {
        private const val TAG = "LogicalCameraMgr"
        const val PREVIEW_WIDTH = 1440
        const val PREVIEW_HEIGHT = 1080
        const val PIP_WIDTH = 640
        const val PIP_HEIGHT = 480
        const val YUV_WIDTH = 640
        const val YUV_HEIGHT = 480
        private const val MIN_SWITCH_INTERVAL_MS = 600L
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val metadataBuffer = MetadataRingBuffer(capacity = 64)

    private var ctrlThread: HandlerThread? = null
    private var ctrlHandler: Handler? = null
    private var uwThread: HandlerThread? = null
    private var uwHandler: Handler? = null
    private var wideThread: HandlerThread? = null
    private var wideHandler: Handler? = null
    private var teleThread: HandlerThread? = null
    private var teleHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var uwReader: ImageReader? = null
    private var wideReader: ImageReader? = null
    private var teleReader: ImageReader? = null

    private var previewSurface: Surface? = null
    private var pipSurface: Surface? = null

    @Volatile var rig: LogicalCameraRig? = null
        private set
    @Volatile var currentStreamMode: StreamMode = StreamMode.ALL_THREE_QUAD
        private set
    @Volatile var activeMainRole: LensRole = LensRole.WIDE
        private set
    @Volatile var activePipRole: LensRole = LensRole.ULTRA_WIDE
        private set

    private val isSwitching = AtomicBoolean(false)
    private var lastSwitchElapsedMs = 0L

    fun discoverLogicalRig(): LogicalCameraRig? {
        for (cameraId in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                continue
            }

            val physicalIds = chars.physicalCameraIds
            if (physicalIds.size < 2) continue

            val candidates = physicalIds.mapNotNull { pid ->
                runCatching {
                    val pChars = cameraManager.getCameraCharacteristics(pid)
                    val fl = pChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                        ?.firstOrNull() ?: return@mapNotNull null
                    val sw = pChars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                        ?.width ?: return@mapNotNull null
                    Triple(pid, pChars, fl * (36.0f / sw))
                }.getOrNull()
            }.sortedBy { it.third }

            if (candidates.size < 2) continue

            val uwCandidate = candidates.first()
            val wideCandidate = candidates
                .filter { it.first != uwCandidate.first }
                .minByOrNull { abs(it.third - 24.0f) }
                ?: candidates[1]
            val teleCandidate = candidates
                .filter {
                    it.first != uwCandidate.first &&
                        it.first != wideCandidate.first &&
                        it.third > wideCandidate.third * 1.4f
                }
                .minByOrNull { abs(it.third - 70.0f) }

            val discovered = LogicalCameraRig(
                logicalId = cameraId,
                ultraWide = buildPhysicalProfile(uwCandidate.first, LensRole.ULTRA_WIDE, uwCandidate.second),
                wide = buildPhysicalProfile(wideCandidate.first, LensRole.WIDE, wideCandidate.second),
                tele = teleCandidate?.let { buildPhysicalProfile(it.first, LensRole.TELE, it.second) }
            )
            rig = discovered
            return discovered
        }
        return null
    }

    @SuppressLint("MissingPermission")
    fun start(surface: Surface, initialMainRole: LensRole = LensRole.WIDE) {
        val currentRig = rig ?: discoverLogicalRig() ?: run {
            frameSink.onCameraError("후면 Logical Multi-Camera를 지원하는 기기가 아닙니다.")
            return
        }
        previewSurface = surface
        activeMainRole = if (initialMainRole == LensRole.TELE && currentRig.tele == null) {
            LensRole.WIDE
        } else {
            initialMainRole
        }
        activePipRole = defaultPipFor(activeMainRole)

        startThreads()
        cameraManager.openCamera(
            currentRig.logicalId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    configureSession(preferredMode = StreamMode.ALL_THREE_QUAD, usePip = pipSurface != null)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    cameraDevice = null
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    cameraDevice = null
                    frameSink.onCameraError("카메라 장치 오류 (code=$error)")
                }
            },
            ctrlHandler
        )
    }

    fun setPipSurface(surface: Surface?) {
        pipSurface = surface
        if (cameraDevice != null && previewSurface != null) {
            ctrlHandler?.post {
                configureSession(preferredMode = StreamMode.ALL_THREE_QUAD, usePip = surface != null)
            }
        }
    }

    fun switchMainLens(targetRole: LensRole, force: Boolean = false) {
        val currentRig = rig ?: return
        if (targetRole == LensRole.TELE && currentRig.tele == null) return
        if (targetRole == activeMainRole) return

        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastSwitchElapsedMs) < MIN_SWITCH_INTERVAL_MS) return
        if (!isSwitching.compareAndSet(false, true)) return

        lastSwitchElapsedMs = now
        val prevMain = activeMainRole
        activeMainRole = targetRole
        activePipRole = if (activePipRole == targetRole) prevMain else defaultPipFor(targetRole)

        ctrlHandler?.post {
            configureSession(preferredMode = StreamMode.ALL_THREE_QUAD, usePip = pipSurface != null)
            isSwitching.set(false)
        }
    }

    fun swapMainAndPip() {
        switchMainLens(activePipRole, force = true)
    }

    private fun defaultPipFor(main: LensRole): LensRole = when (main) {
        LensRole.ULTRA_WIDE -> LensRole.WIDE
        LensRole.WIDE -> LensRole.ULTRA_WIDE
        LensRole.TELE -> LensRole.ULTRA_WIDE
    }

    private fun configureSession(preferredMode: StreamMode, usePip: Boolean) {
        val device = cameraDevice ?: return
        val currentRig = rig ?: return
        val surface = previewSurface ?: return
        val handler = ctrlHandler ?: return

        closeSessionOnly()

        val hasTele = currentRig.tele != null
        val attempts = mutableListOf<Pair<StreamMode, Boolean>>()
        if (usePip && pipSurface != null) {
            if (hasTele) attempts += StreamMode.ALL_THREE_QUAD to true
            attempts += StreamMode.ALL_THREE_TRIPLE to true
            attempts += StreamMode.DUAL_STREAM_FALLBACK to true
        }
        if (hasTele && preferredMode == StreamMode.ALL_THREE_QUAD) {
            attempts += StreamMode.ALL_THREE_QUAD to false
        }
        attempts += StreamMode.ALL_THREE_TRIPLE to false
        attempts += StreamMode.DUAL_STREAM_FALLBACK to false

        val executor = Executor { cmd -> handler.post(cmd) }

        for ((idx, attempt) in attempts.withIndex()) {
            val (mode, withPip) = attempt
            val activePip = if (withPip) pipSurface else null
            setupImageReaders(mode, hasTele)
            val configs = buildOutputConfigs(currentRig, surface, activePip, mode)
            val nextAttempt = attempts.getOrNull(idx + 1)
            val callback = createSessionCallback(device, currentRig, mode, withPip, nextAttempt)
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                configs,
                executor,
                callback
            )

            val supported = if (idx == attempts.lastIndex) {
                true
            } else {
                runCatching { device.isSessionConfigurationSupported(sessionConfig) }.getOrDefault(false)
            }

            if (supported) {
                currentStreamMode = mode
                val created = runCatching { device.createCaptureSession(sessionConfig) }
                if (created.isSuccess) {
                    Log.i(TAG, "세션 구성: ${mode.label}, PIP=$withPip (main=${activeMainRole.label}, pip=${activePipRole.label})")
                    return
                }
            }
        }
        frameSink.onCameraError("사용 가능한 카메라 스트림 구성을 찾지 못했습니다.")
    }

    private fun buildOutputConfigs(
        rig: LogicalCameraRig,
        preview: Surface,
        pip: Surface?,
        mode: StreamMode
    ): List<OutputConfiguration> {
        val list = mutableListOf<OutputConfiguration>()
        val mainProfile = rig.profileFor(activeMainRole)

        // 1) 메인 프리뷰 Surface
        list += OutputConfiguration(preview).apply {
            setPhysicalCameraId(mainProfile.physicalId)
        }
        // 2) PIP 보조 프리뷰 Surface (있을 때)
        if (pip != null && pip.isValid) {
            val pipProfile = rig.profileFor(activePipRole)
            list += OutputConfiguration(pip).apply {
                setPhysicalCameraId(pipProfile.physicalId)
            }
        }
        // 3) 초광각 YUV
        uwReader?.surface?.let { s ->
            list += OutputConfiguration(s).apply {
                setPhysicalCameraId(rig.ultraWide.physicalId)
            }
        }

        when (mode) {
            StreamMode.ALL_THREE_QUAD -> {
                wideReader?.surface?.let { s ->
                    list += OutputConfiguration(s).apply {
                        setPhysicalCameraId(rig.wide.physicalId)
                    }
                }
                rig.tele?.let { teleProfile ->
                    teleReader?.surface?.let { s ->
                        list += OutputConfiguration(s).apply {
                            setPhysicalCameraId(teleProfile.physicalId)
                        }
                    }
                }
            }
            StreamMode.ALL_THREE_TRIPLE -> {
                if (activeMainRole == LensRole.TELE && rig.tele != null) {
                    teleReader?.surface?.let { s ->
                        list += OutputConfiguration(s).apply {
                            setPhysicalCameraId(rig.tele.physicalId)
                        }
                    }
                } else {
                    wideReader?.surface?.let { s ->
                        list += OutputConfiguration(s).apply {
                            setPhysicalCameraId(rig.wide.physicalId)
                        }
                    }
                }
            }
            StreamMode.DUAL_STREAM_FALLBACK -> Unit
        }
        return list
    }

    private fun createSessionCallback(
        device: CameraDevice,
        rig: LogicalCameraRig,
        attemptedMode: StreamMode,
        withPip: Boolean,
        nextAttempt: Pair<StreamMode, Boolean>?
    ) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            captureSession = session
            currentStreamMode = attemptedMode
            frameSink.onStreamModeChanged(attemptedMode, activeMainRole, activePipRole)
            startRepeatingCapture(device, session, rig, withPip)
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            if (nextAttempt != null) {
                configureSession(preferredMode = nextAttempt.first, usePip = nextAttempt.second)
            } else {
                frameSink.onCameraError("카메라 세션 구성 실패 (${attemptedMode.label})")
            }
        }
    }

    private fun startRepeatingCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        rig: LogicalCameraRig,
        withPip: Boolean
    ) {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            previewSurface?.let { if (it.isValid) addTarget(it) }
            if (withPip) {
                pipSurface?.let { if (it.isValid) addTarget(it) }
            }
            uwReader?.surface?.let { addTarget(it) }
            wideReader?.surface?.let { addTarget(it) }
            teleReader?.surface?.let { addTarget(it) }
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
        }

        session.setRepeatingRequest(
            builder.build(),
            object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    extractAndStoreMetadata(result, rig)
                }
            },
            ctrlHandler
        )
    }

    private fun extractAndStoreMetadata(result: TotalCaptureResult, rig: LogicalCameraRig) {
        val physicalResults = result.physicalCameraTotalResults
        val logicalTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: SystemClock.elapsedRealtimeNanos()
        val zoomRatio = result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1.0f

        fun record(profile: PhysicalLensProfile) {
            val pRes: CaptureResult = physicalResults[profile.physicalId] ?: result
            val ts = pRes.get(CaptureResult.SENSOR_TIMESTAMP) ?: logicalTs
            val focusDist = pRes.get(CaptureResult.LENS_FOCUS_DISTANCE)
                ?: result.get(CaptureResult.LENS_FOCUS_DISTANCE)
                ?: -1f
            val afState = pRes.get(CaptureResult.CONTROL_AF_STATE)
                ?: result.get(CaptureResult.CONTROL_AF_STATE)
                ?: CaptureResult.CONTROL_AF_STATE_INACTIVE
            val focal = pRes.get(CaptureResult.LENS_FOCAL_LENGTH) ?: profile.focalLengthMm
            val crop = pRes.get(CaptureResult.SCALER_CROP_REGION)
                ?: result.get(CaptureResult.SCALER_CROP_REGION)

            metadataBuffer.put(
                PhysicalFrameMeta(
                    timestampNs = ts,
                    lensRole = profile.role,
                    focusDistanceDiopters = focusDist,
                    afState = afState,
                    focalLengthMm = focal,
                    zoomRatio = zoomRatio,
                    cropLeft = crop?.left ?: 0,
                    cropTop = crop?.top ?: 0,
                    cropRight = crop?.right ?: profile.activeArrayWidth,
                    cropBottom = crop?.bottom ?: profile.activeArrayHeight
                )
            )
        }

        record(rig.ultraWide)
        record(rig.wide)
        rig.tele?.let { record(it) }
    }

    private fun setupImageReaders(mode: StreamMode, hasTele: Boolean) {
        uwReader?.close(); uwReader = null
        wideReader?.close(); wideReader = null
        teleReader?.close(); teleReader = null

        uwReader = makeReader(LensRole.ULTRA_WIDE, uwHandler)

        when (mode) {
            StreamMode.ALL_THREE_QUAD -> {
                wideReader = makeReader(LensRole.WIDE, wideHandler)
                if (hasTele) {
                    teleReader = makeReader(LensRole.TELE, teleHandler)
                }
            }
            StreamMode.ALL_THREE_TRIPLE -> {
                if (activeMainRole == LensRole.TELE && hasTele) {
                    teleReader = makeReader(LensRole.TELE, teleHandler)
                } else {
                    wideReader = makeReader(LensRole.WIDE, wideHandler)
                }
            }
            StreamMode.DUAL_STREAM_FALLBACK -> Unit
        }
    }

    private fun makeReader(role: LensRole, handler: Handler?): ImageReader =
        ImageReader.newInstance(YUV_WIDTH, YUV_HEIGHT, ImageFormat.YUV_420_888, 3).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val nowNs = SystemClock.elapsedRealtimeNanos()
                try {
                    val meta = metadataBuffer.findMatch(role, image.timestamp)
                    frameSink.onFrameReady(role, image, meta, nowNs)
                } finally {
                    image.close()
                }
            }, handler)
        }

    private fun startThreads() {
        if (ctrlThread != null) return
        ctrlThread = HandlerThread("CameraCtrl").apply { start(); ctrlHandler = Handler(looper) }
        uwThread = HandlerThread("UW-Frames").apply { start(); uwHandler = Handler(looper) }
        wideThread = HandlerThread("Wide-Frames").apply { start(); wideHandler = Handler(looper) }
        teleThread = HandlerThread("Tele-Frames").apply { start(); teleHandler = Handler(looper) }
    }

    private fun closeSessionOnly() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
    }

    fun stop() {
        closeSessionOnly()
        uwReader?.close(); uwReader = null
        wideReader?.close(); wideReader = null
        teleReader?.close(); teleReader = null
        cameraDevice?.close(); cameraDevice = null
        metadataBuffer.clear()
        listOf(ctrlThread, uwThread, wideThread, teleThread).forEach { it?.quitSafely() }
        ctrlThread = null; uwThread = null; wideThread = null; teleThread = null
        ctrlHandler = null; uwHandler = null; wideHandler = null; teleHandler = null
    }
}
