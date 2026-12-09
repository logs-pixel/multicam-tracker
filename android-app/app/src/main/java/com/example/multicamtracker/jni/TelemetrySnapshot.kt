package com.example.multicamtracker.jni

import com.example.multicamtracker.camera.LensRole
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class TrackStatus(val code: Int, val label: String) {
    STANDBY(0, "STANDBY"),
    SEARCHING(1, "SEARCHING"),
    LOCKED(2, "LOCKED"),
    ASSIST(3, "ASSIST"),
    LOST(4, "LOST");

    companion object {
        fun fromCode(code: Int): TrackStatus = entries.firstOrNull { it.code == code } ?: STANDBY
    }
}

enum class DepthSource(val code: Int, val label: String) {
    NONE(0, "N/A"),
    STEREO(1, "STEREO"),
    FOCUS(2, "AF-DIST"),
    PINHOLE(3, "PINHOLE");

    companion object {
        fun fromCode(code: Int): DepthSource = entries.firstOrNull { it.code == code } ?: NONE
    }
}

data class NormBBox(
    val cx: Float = 0.5f,
    val cy: Float = 0.5f,
    val w: Float = 0f,
    val h: Float = 0f
)

data class TrailPt(val x: Float, val y: Float)

data class TelemetrySnapshot(
    val uwStatus: TrackStatus = TrackStatus.STANDBY,
    val wideStatus: TrackStatus = TrackStatus.STANDBY,
    val teleStatus: TrackStatus = TrackStatus.STANDBY,
    val activeMainLens: LensRole = LensRole.WIDE,
    val recommendedMainLens: LensRole = LensRole.WIDE,
    val streamMode: Int = 3,
    val hasTarget: Boolean = false,
    val depthSource: DepthSource = DepthSource.NONE,
    val thermalStatus: Int = 0,
    val droppedFrames: Int = 0,
    val mainBox: NormBBox = NormBBox(),
    val uwBox: NormBBox = NormBBox(),
    val distanceM: Float = 0f,
    val speedMps: Float = 0f,
    val azimuthDeg: Float = 0f,
    val elevationDeg: Float = 0f,
    val confidence: Float = 0f,
    val uwFps: Float = 0f,
    val wideFps: Float = 0f,
    val teleFps: Float = 0f,
    val inferLatencyMs: Float = 0f,
    val jniLatencyMs: Float = 0f,
    val trail: List<TrailPt> = emptyList()
) {
    companion object {
        fun fromDirectBuffer(buf: ByteBuffer): TelemetrySnapshot {
            buf.order(ByteOrder.LITTLE_ENDIAN)
            buf.rewind()

            val sUw = TrackStatus.fromCode(buf.get().toInt() and 0xFF)
            val sWide = TrackStatus.fromCode(buf.get().toInt() and 0xFF)
            val sTele = TrackStatus.fromCode(buf.get().toInt() and 0xFF)
            val active = LensRole.fromId(buf.get().toInt() and 0xFF)
            val rec = LensRole.fromId(buf.get().toInt() and 0xFF)
            val streamMode = buf.get().toInt() and 0xFF
            val hasTarget = (buf.get().toInt() and 0xFF) != 0
            val depthSource = DepthSource.fromCode(buf.get().toInt() and 0xFF)

            val thermal = buf.get().toInt() and 0xFF
            val trailLen = (buf.get().toInt() and 0xFF).coerceAtMost(24)
            buf.get(); buf.get() // padding

            val dropped = buf.int

            val mainBox = NormBBox(buf.float, buf.float, buf.float, buf.float)
            val uwBox = NormBBox(buf.float, buf.float, buf.float, buf.float)

            val distM = buf.float
            val speed = buf.float
            val az = buf.float
            val el = buf.float
            val conf = buf.float

            val uwFps = buf.float
            val wideFps = buf.float
            val teleFps = buf.float
            val inferMs = buf.float
            val jniMs = buf.float

            val trail = ArrayList<TrailPt>(trailLen)
            for (i in 0 until trailLen) {
                trail.add(TrailPt(buf.float, buf.float))
            }

            return TelemetrySnapshot(
                uwStatus = sUw,
                wideStatus = sWide,
                teleStatus = sTele,
                activeMainLens = active,
                recommendedMainLens = rec,
                streamMode = streamMode,
                hasTarget = hasTarget,
                depthSource = depthSource,
                thermalStatus = thermal,
                droppedFrames = dropped,
                mainBox = mainBox,
                uwBox = uwBox,
                distanceM = distM,
                speedMps = speed,
                azimuthDeg = az,
                elevationDeg = el,
                confidence = conf,
                uwFps = uwFps,
                wideFps = wideFps,
                teleFps = teleFps,
                inferLatencyMs = inferMs,
                jniLatencyMs = jniMs,
                trail = trail
            )
        }
    }
}
