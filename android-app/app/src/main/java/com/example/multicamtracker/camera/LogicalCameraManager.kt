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
    fun onStreamModeChanged(mode: StreamMode, activeMainRole: LensRole)
    fun onCameraError(message: String)
}

class LogicalCameraManager(
    context: Context,
    private val frameSink: FrameSink
) {
    companion object {
        private const val TAG = "LogicalCameraMgr"
        const val UW_WIDTH = 640
        const val UW_HEIGHT = 480
        const val AUX_WIDTH = 1280
        const val AUX_HEIGHT = 720
        private const val MIN_SWITCH_INTERVAL_MS = 1200L
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val metadataBuffer = MetadataRingBuffer(capacity = 48)

    private var ctrlThread: HandlerThread? = null
    private var ctrlHandler: Handler? = null
    private var uwThread: HandlerThread? = null
    private var uwHandler: Handler? = null
    private var auxThread: HandlerThread? = null
    private var auxHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var uwReader: ImageReader? = null
    private var auxReader: ImageReader? = null
    private var previewSurface: Surface? = null

    @Volatile var rig: LogicalCameraRig? = null
        private set
    @Volatile var currentStreamMode: StreamMode = StreamMode.TRIPLE_STREAM
        private set
    @Volatile var activeMainRole: LensRole = LensRole.WIDE
        private set

    private val isSwitching = AtomicBoolean(false)
    private var lastSwitchElapsedMs = 0L

    fun discoverLogicalRig(): LogicalCameraRig? {
        for (cameraId in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            val isLogical = caps.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA
            )
            if (!isLogical) continue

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
                .minByOrNull { abs(it.third - 26.0f) }
                ?: candidates[1]
            val teleCandidate = candidates
                .filter {
                    it.first != uwCandidate.first &&
                        it.first != wideCandidate.first &&
                        it.third > wideCandidate.third * 1.5f
                }
                .minByOrNull { abs(it.third - 85.0f) }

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

        startThreads()
        cameraManager.openCamera(
            currentRig.logicalId,
            object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    cameraDevice = device
                    configureSession(preferTripleStream = true)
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

    fun switchMainLens(targetRole: LensRole, force: Boolean = false) {
        val currentRig = rig ?: return
        if (targetRole == LensRole.ULTRA_WIDE) return
        if (targetRole == LensRole.TELE && currentRig.tele == null) return
        if (targetRole == activeMainRole) return

        val now = SystemClock.elapsedRealtime()
        if (!force && (now - lastSwitchElapsedMs) < MIN_SWITCH_INTERVAL_MS) return
        if (!isSwitching.compareAndSet(false, true)) return

        lastSwitchElapsedMs = now
        activeMainRole = targetRole
        ctrlHandler?.post {
            configureSession(preferTripleStream = (currentStreamMode == StreamMode.TRIPLE_STREAM))
            isSwitching.set(false)
        }
    }

    private fun configureSession(preferTripleStream: Boolean) {
        val device = cameraDevice ?: return
        val currentRig = rig ?: return
        val surface = previewSurface ?: return
        val handler = ctrlHandler ?: return

        closeSessionOnly()
        setupImageReaders(enableAux = preferTripleStream)

        val uwProfile = currentRig.ultraWide
        val mainProfile = currentRig.profileFor(activeMainRole)

        val uwConfig = OutputConfiguration(uwReader!!.surface).apply {
            setPhysicalCameraId(uwProfile.physicalId)
        }
        val previewConfig = OutputConfiguration(surface).apply {
            setPhysicalCameraId(mainProfile.physicalId)
        }

        val executor = Executor { cmd -> handler.post(cmd) }
        val stateCallback = createSessionCallback(device, uwProfile, mainProfile, preferTripleStream)

        if (preferTripleStream && auxReader != null) {
            val auxConfig = OutputConfiguration(auxReader!!.surface).apply {
                setPhysicalCameraId(mainProfile.physicalId)
            }
            val tripleSessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                listOf(uwConfig, previewConfig, auxConfig),
                executor,
                stateCallback
            )

            val supported = runCatching {
                device.isSessionConfigurationSupported(tripleSessionConfig)
            }.getOrDefault(false)

            if (supported) {
                currentStreamMode = StreamMode.TRIPLE_STREAM
                runCatching { device.createCaptureSession(tripleSessionConfig) }
                    .onFailure {
                        Log.w(TAG, "3-스트림 세션 생성 예외 -> 2-스트림 폴백", it)
                        fallbackToDualStream(device, uwConfig, previewConfig, uwProfile, mainProfile, executor)
                    }
                return
            }
        }

        fallbackToDualStream(device, uwConfig, previewConfig, uwProfile, mainProfile, executor)
    }

    private fun fallbackToDualStream(
        device: CameraDevice,
        uwConfig: OutputConfiguration,
        previewConfig: OutputConfiguration,
        uwProfile: PhysicalLensProfile,
        mainProfile: PhysicalLensProfile,
        executor: Executor
    ) {
        auxReader?.close()
        auxReader = null
        currentStreamMode = StreamMode.DUAL_STREAM_FALLBACK

        val dualCallback = createSessionCallback(device, uwProfile, mainProfile, isTripleAttempt = false)
        val dualSessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(uwConfig, previewConfig),
            executor,
            dualCallback
        )
        runCatching { device.createCaptureSession(dualSessionConfig) }
            .onFailure { frameSink.onCameraError("2-스트림 폴백 세션 생성 실패: ${it.message}") }
    }

    private fun createSessionCallback(
        device: CameraDevice,
        uwProfile: PhysicalLensProfile,
        mainProfile: PhysicalLensProfile,
        isTripleAttempt: Boolean
    ) = object : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            captureSession = session
            frameSink.onStreamModeChanged(currentStreamMode, activeMainRole)
            startRepeatingCapture(device, session, uwProfile, mainProfile)
        }

        override fun onConfigureFailed(session: CameraCaptureSession) {
            if (isTripleAttempt) {
                configureSession(preferTripleStream = false)
            } else {
                frameSink.onCameraError("카메라 세션 구성 실패 (activeMain=${activeMainRole.label})")
            }
        }
    }

    private fun startRepeatingCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        uwProfile: PhysicalLensProfile,
        mainProfile: PhysicalLensProfile
    ) {
        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(uwReader!!.surface)
            addTarget(previewSurface!!)
            if (currentStreamMode == StreamMode.TRIPLE_STREAM) {
                auxReader?.surface?.let { addTarget(it) }
            }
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
                    extractAndStoreMetadata(result, uwProfile, mainProfile)
                }
            },
            ctrlHandler
        )
    }

    private fun extractAndStoreMetadata(
        result: TotalCaptureResult,
        uwProfile: PhysicalLensProfile,
        mainProfile: PhysicalLensProfile
    ) {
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

        record(uwProfile)
        record(mainProfile)
    }

    private fun setupImageReaders(enableAux: Boolean) {
        uwReader?.close()
        uwReader = ImageReader.newInstance(UW_WIDTH, UW_HEIGHT, ImageFormat.YUV_420_888, 3).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                val nowNs = SystemClock.elapsedRealtimeNanos()
                try {
                    val meta = metadataBuffer.findMatch(LensRole.ULTRA_WIDE, image.timestamp)
                    frameSink.onFrameReady(LensRole.ULTRA_WIDE, image, meta, nowNs)
                } finally {
                    image.close()
                }
            }, uwHandler)
        }

        auxReader?.close()
        auxReader = if (enableAux) {
            ImageReader.newInstance(AUX_WIDTH, AUX_HEIGHT, ImageFormat.YUV_420_888, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val nowNs = SystemClock.elapsedRealtimeNanos()
                    try {
                        val role = activeMainRole
                        val meta = metadataBuffer.findMatch(role, image.timestamp)
                        frameSink.onFrameReady(role, image, meta, nowNs)
                    } finally {
                        image.close()
                    }
                }, auxHandler)
            }
        } else null
    }

    private fun startThreads() {
        if (ctrlThread != null) return
        ctrlThread = HandlerThread("CameraCtrl").apply { start(); ctrlHandler = Handler(looper) }
        uwThread = HandlerThread("UW-Frames").apply { start(); uwHandler = Handler(looper) }
        auxThread = HandlerThread("Aux-Frames").apply { start(); auxHandler = Handler(looper) }
    }

    private fun closeSessionOnly() {
        runCatching { captureSession?.stopRepeating() }
        runCatching { captureSession?.close() }
        captureSession = null
    }

    fun stop() {
        closeSessionOnly()
        uwReader?.close(); uwReader = null
        auxReader?.close(); auxReader = null
        cameraDevice?.close(); cameraDevice = null
        metadataBuffer.clear()
        listOf(ctrlThread, uwThread, auxThread).forEach { it?.quitSafely() }
        ctrlThread = null; uwThread = null; auxThread = null
        ctrlHandler = null; uwHandler = null; auxHandler = null
    }
}
