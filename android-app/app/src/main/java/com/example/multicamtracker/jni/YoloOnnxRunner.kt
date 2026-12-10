package com.example.multicamtracker.jni

import android.content.Context
import android.media.Image
import android.os.SystemClock
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import com.example.multicamtracker.camera.LensRole
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Collections
import java.util.EnumSet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 갤럭시 S25+ (Snapdragon 8 Elite) 초저지연 YOLOv8n (416x416) 비동기 추론기.
 * - 640 -> 416 해상도 최적화로 연산량 2.4배 단축 (15~25ms급 반응속도)
 * - NNAPI FP16 하드웨어 가속 + XNNPACK 6스레드 병렬 최적화
 * - 입출력 텐서 사전 할당(Zero-GC)
 */
class YoloOnnxRunner(
    context: Context,
    private val bridge: NativeTrackerBridge
) : AutoCloseable {
    companion object {
        private const val TAG = "YoloOnnxRunner"
        const val INPUT_SIZE = 416
        private const val MODEL_ASSET_PATH = "models/yolov8n.onnx"
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null
    private var inputName: String = "images"

    private val busy = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "YoloInference416").apply { priority = Thread.MAX_PRIORITY }
    }

    private val tensorByteBuf: ByteBuffer = ByteBuffer
        .allocateDirect(3 * INPUT_SIZE * INPUT_SIZE * 4)
        .order(ByteOrder.nativeOrder())
    private val tensorFloatBuf: FloatBuffer = tensorByteBuf.asFloatBuffer()
    private val letterboxMeta = FloatArray(5)
    private var reusableOutArray: FloatArray = FloatArray(0)

    @Volatile var isModelReady: Boolean = false
        private set

    init {
        executor.execute {
            runCatching {
                val modelBytes = context.assets.open(MODEL_ASSET_PATH).use { it.readBytes() }
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setIntraOpNumThreads(6)
                    // Snapdragon 8 Elite NPU/GPU FP16 가속 우선 시도
                    runCatching {
                        addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
                    }.onFailure {
                        Log.w(TAG, "NNAPI FP16 미지원, XNNPACK 6스레드로 실행: ${it.message}")
                    }
                    runCatching {
                        addXnnpack(mapOf("intra_op_num_threads" to "6"))
                    }
                }
                val created = env.createSession(modelBytes, opts)
                session = created
                inputName = created.inputNames.firstOrNull() ?: "images"
                isModelReady = true
                Log.i(TAG, "YOLOv8n 416x416 초저지연 ONNX 로드 완료")
            }.onFailure { e ->
                Log.e(TAG, "YOLOv8n 모델 로드 실패: ${e.message}", e)
            }
        }
    }

    fun trySubmitFrame(role: LensRole, image: Image, timestampNs: Long): Boolean {
        if (!isModelReady || session == null) return false
        if (!busy.compareAndSet(false, true)) return false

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
                        val needed = outBuf.remaining()
                        if (reusableOutArray.size != needed) {
                            reusableOutArray = FloatArray(needed)
                        }
                        outBuf.get(reusableOutArray)
                        val inferMs = (SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000f
                        bridge.ingestYoloOutput(
                            role = role,
                            rawOutput = reusableOutArray,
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
