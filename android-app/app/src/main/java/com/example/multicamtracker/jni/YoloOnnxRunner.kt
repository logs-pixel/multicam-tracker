package com.example.multicamtracker.jni

import android.content.Context
import android.media.Image
import android.os.SystemClock
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.example.multicamtracker.camera.LensRole
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ONNX Runtime Android (NNAPI NPU + XNNPACK SIMD) 기반 고속 YOLOv8n 비동기 추론기.
 * Rust가 YUV -> 세로 정방향 320x320 RGB 텐서로 변환한 직후 Image를 즉시 닫고,
 * 전용 백그라운드 스레드에서 Latest-Frame-Wins 방식으로 추론하여 프레임 지연을 방지합니다.
 */
class YoloOnnxRunner(
    context: Context,
    private val bridge: NativeTrackerBridge
) : AutoCloseable {
    companion object {
        private const val TAG = "YoloOnnxRunner"
        const val INPUT_SIZE = 320
        private const val MODEL_ASSET_PATH = "models/yolov8n.onnx"
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var inputName: String = "images"

    private val busy = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "YoloInference").apply { priority = Thread.MAX_PRIORITY - 1 }
    }

    // 1 x 3 x 320 x 320 float32 DirectByteBuffer (사전 할당, Zero-GC)
    private val tensorByteBuf: ByteBuffer = ByteBuffer
        .allocateDirect(3 * INPUT_SIZE * INPUT_SIZE * 4)
        .order(ByteOrder.nativeOrder())
    private val tensorFloatBuf: FloatBuffer = tensorByteBuf.asFloatBuffer()
    private val letterboxMeta = FloatArray(5)

    @Volatile var isModelReady: Boolean = false
        private set

    init {
        executor.execute {
            runCatching {
                val modelBytes = context.assets.open(MODEL_ASSET_PATH).use { it.readBytes() }
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(4)
                    // NNAPI (NPU/DSP/GPU) 우선 시도, 미지원 기기에서는 자동으로 XNNPACK/CPU 폴백
                    runCatching { addNnapi() }
                        .onFailure { Log.w(TAG, "NNAPI 비활성, XNNPACK/CPU로 폴백: ${it.message}") }
                    runCatching {
                        addXnnpack(mapOf("intra_op_num_threads" to "4"))
                    }
                }
                val created = env.createSession(modelBytes, opts)
                session = created
                inputName = created.inputNames.firstOrNull() ?: "images"
                isModelReady = true
                Log.i(TAG, "YOLOv8n ONNX 로드 완료 (input=$inputName)")
            }.onFailure { e ->
                Log.e(TAG, "YOLOv8n 모델 로드 실패: ${e.message}", e)
            }
        }
    }

    /**
     * 추론기가 유휴 상태일 때만 현재 Image를 Rust로 빠르게 텐서화하고 백그라운드 추론을 예약합니다.
     * Image는 이 함수가 리턴된 직후 호출자(CameraManager)가 바로 close() 할 수 있습니다.
     */
    fun trySubmitFrame(role: LensRole, image: Image, timestampNs: Long): Boolean {
        if (!isModelReady || session == null) return false
        if (!busy.compareAndSet(false, true)) return false

        // Image가 살아있는 동안 Rust(Rayon)로 1~2ms 안에 YUV -> 320x320 RGB 텐서 작성
        bridge.prepareYoloTensor(
            role = role,
            image = image,
            inputSize = INPUT_SIZE,
            outTensorBuffer = tensorByteBuf,
            outMeta = letterboxMeta
        )

        val scale = letterboxMeta[0]
        val padX = letterboxMeta[1]
        val padY = letterboxMeta[2]
        val uprightW = letterboxMeta[3]
        val uprightH = letterboxMeta[4]

        executor.execute {
            val startNs = SystemClock.elapsedRealtimeNanos()
            try {
                val activeSession = session ?: return@execute
                tensorFloatBuf.rewind()
                val shape = longArrayOf(1, 3, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
                OnnxTensor.createTensor(env, tensorFloatBuf, shape).use { inputTensor ->
                    activeSession.run(Collections.singletonMap(inputName, inputTensor)).use { result ->
                        val outTensor = result[0] as? OnnxTensor ?: return@use
                        val outBuf = outTensor.floatBuffer
                        val raw = FloatArray(outBuf.remaining())
                        outBuf.get(raw)
                        val inferMs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000f
                        bridge.ingestYoloOutput(
                            role = role,
                            rawOutput = raw,
                            inputSize = INPUT_SIZE,
                            scale = scale,
                            padX = padX,
                            padY = padY,
                            uprightW = uprightW,
                            uprightH = uprightH,
                            inferMs = inferMs,
                            timestampNs = timestampNs
                        )
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "YOLO 추론 프레임 오류: ${e.message}")
            } finally {
                busy.set(false)
            }
        }
        return true
    }

    override fun close() {
        isModelReady = false
        executor.shutdownNow()
        runCatching { session?.close() }
        session = null
    }
}
