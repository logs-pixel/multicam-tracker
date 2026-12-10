package com.example.multicamtracker.jni

import android.media.Image
import android.os.SystemClock
import com.example.multicamtracker.camera.LensRole
import com.example.multicamtracker.camera.PhysicalFrameMeta
import com.example.multicamtracker.camera.PhysicalLensProfile
import com.example.multicamtracker.camera.StreamMode
import java.nio.ByteBuffer
import java.nio.ByteOrder

class NativeTrackerBridge : AutoCloseable {
    companion object {
        init {
            System.loadLibrary("multicam_tracker")
        }
    }

    private var handlePtr: Long = nativeCreate()
    private val telemetryBuf: ByteBuffer = ByteBuffer.allocateDirect(2048).order(ByteOrder.LITTLE_ENDIAN)

    fun configureLens(profile: PhysicalLensProfile) {
        if (handlePtr == 0L) return
        nativeConfigureLens(
            handlePtr,
            profile.role.id,
            profile.focalLengthMm,
            profile.sensorWidthMm,
            profile.sensorHeightMm,
            profile.horizontalFovDeg,
            profile.verticalFovDeg,
            profile.intrinsicCalibration,
            profile.poseRotation,
            profile.poseTranslation,
            profile.activeArrayWidth,
            profile.activeArrayHeight,
            profile.sensorOrientation
        )
    }

    fun setStreamMode(mode: StreamMode, activeMain: LensRole) {
        if (handlePtr == 0L) return
        nativeSetStreamMode(handlePtr, mode.code, activeMain.id)
    }

    fun setThermalStatus(status: Int) {
        if (handlePtr == 0L) return
        nativeSetThermalStatus(handlePtr, status)
    }

    fun setClassFilter(filter: ClassFilter) {
        if (handlePtr == 0L) return
        nativeSetClassFilter(handlePtr, filter.code)
    }

    fun setGyro(gx: Float, gy: Float, gz: Float) {
        if (handlePtr == 0L) return
        nativeSetGyro(handlePtr, gx, gy, gz)
    }

    fun setTargetTap(normX: Float, normY: Float) {
        if (handlePtr == 0L) return
        nativeSetTargetTap(handlePtr, normX, normY)
    }

    fun clearTarget() {
        if (handlePtr == 0L) return
        nativeClearTarget(handlePtr)
    }

    fun submitImage(role: LensRole, image: Image, meta: PhysicalFrameMeta?, capturedElapsedNs: Long) {
        if (handlePtr == 0L) return
        val yPlane = image.planes[0]
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val jniLatencyMs = ((nowNs - capturedElapsedNs).coerceAtLeast(0L)) / 1_000_000f

        nativeSubmitYPlane(
            handlePtr,
            role.id,
            yPlane.buffer,
            image.width,
            image.height,
            yPlane.rowStride,
            image.timestamp,
            meta?.focusDistanceDiopters ?: -1f,
            meta?.afState ?: 0,
            meta?.focalLengthMm ?: 0f,
            meta?.zoomRatio ?: 1.0f,
            jniLatencyMs
        )
    }

    fun prepareYoloTensor(
        role: LensRole,
        image: Image,
        inputSize: Int,
        outTensorBuffer: ByteBuffer,
        outMeta: FloatArray
    ) {
        if (handlePtr == 0L) return
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]
        nativePrepareYoloTensor(
            handlePtr,
            role.id,
            yP.buffer,
            uP.buffer,
            vP.buffer,
            image.width,
            image.height,
            yP.rowStride,
            uP.rowStride,
            uP.pixelStride,
            inputSize,
            outTensorBuffer,
            outMeta
        )
    }

    fun ingestYoloOutput(
        role: LensRole,
        rawOutput: FloatArray,
        inputSize: Int,
        scale: Float,
        padX: Float,
        padY: Float,
        uprightW: Float,
        uprightH: Float,
        inferMs: Float,
        timestampNs: Long
    ) {
        if (handlePtr == 0L) return
        nativeIngestYoloOutput(
            handlePtr,
            role.id,
            rawOutput,
            inputSize,
            scale,
            padX,
            padY,
            uprightW,
            uprightH,
            inferMs,
            timestampNs
        )
    }

    fun pollTelemetry(): TelemetrySnapshot {
        if (handlePtr == 0L) return TelemetrySnapshot()
        val written = nativePollTelemetry(handlePtr, telemetryBuf)
        if (written <= 0) return TelemetrySnapshot()
        return TelemetrySnapshot.fromDirectBuffer(telemetryBuf)
    }

    override fun close() {
        if (handlePtr != 0L) {
            nativeDestroy(handlePtr)
            handlePtr = 0L
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handlePtr: Long)
    private external fun nativeConfigureLens(
        handlePtr: Long,
        roleId: Int,
        focalMm: Float,
        sensorWMm: Float,
        sensorHMm: Float,
        hfovDeg: Float,
        vfovDeg: Float,
        intrinsic: FloatArray,
        poseRot: FloatArray,
        poseTrans: FloatArray,
        activeW: Int,
        activeH: Int,
        sensorOrientation: Int
    )
    private external fun nativeSetStreamMode(handlePtr: Long, streamMode: Int, activeMainRole: Int)
    private external fun nativeSetThermalStatus(handlePtr: Long, thermalStatus: Int)
    private external fun nativeSetClassFilter(handlePtr: Long, filterCode: Int)
    private external fun nativeSetGyro(handlePtr: Long, gx: Float, gy: Float, gz: Float)
    private external fun nativeSetTargetTap(handlePtr: Long, normX: Float, normY: Float)
    private external fun nativeClearTarget(handlePtr: Long)
    private external fun nativeSubmitYPlane(
        handlePtr: Long,
        roleId: Int,
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        timestampNs: Long,
        focusDiopters: Float,
        afState: Int,
        focalMm: Float,
        zoomRatio: Float,
        jniLatencyMs: Float
    )
    private external fun nativePrepareYoloTensor(
        handlePtr: Long,
        roleId: Int,
        yBuf: ByteBuffer,
        uBuf: ByteBuffer,
        vBuf: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        inputSize: Int,
        outTensorBuf: ByteBuffer,
        outMetaArr: FloatArray
    )
    private external fun nativeIngestYoloOutput(
        handlePtr: Long,
        roleId: Int,
        rawOutput: FloatArray,
        inputSize: Int,
        scale: Float,
        padX: Float,
        padY: Float,
        uprightW: Float,
        uprightH: Float,
        inferMs: Float,
        timestampNs: Long
    )
    private external fun nativePollTelemetry(handlePtr: Long, outBuffer: ByteBuffer): Int
}
