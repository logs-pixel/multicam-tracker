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
    PINHOLE(3, "PINHOLE"),
    TRICAM_FUSED(4, "3-CAM");

    companion object {
        fun fromCode(code: Int): DepthSource = entries.firstOrNull { it.code == code } ?: NONE
    }
}

enum class ClassFilter(val code: Int, val label: String) {
    ALL(0, "전체"),
    PERSON(1, "사람"),
    VEHICLE(2, "차량"),
    ANIMAL(3, "동물"),
    OBJECT(4, "사물");
}

data class NormBBox(
    val cx: Float = 0.5f,
    val cy: Float = 0.5f,
    val w: Float = 0f,
    val h: Float = 0f
)

data class TrailPt(val x: Float = 0.5f, val y: Float = 0.5f)

data class LockedTarget(
    val slotId: Int,
    val classId: Int,
    val bbox: NormBBox,
    val distanceM: Float,
    val speedMps: Float,
    val azimuthDeg: Float,
    val elevationDeg: Float,
    val confidence: Float,
    val depthSource: DepthSource
)

data class CandidateBox(
    val bbox: NormBBox,
    val confidence: Float,
    val classId: Int,
    val distanceM: Float,
    val azimuthDeg: Float
)

object CocoLabels {
    private val map = mapOf(
        0 to "사람", 1 to "자전거", 2 to "자동차", 3 to "오토바이", 4 to "비행기",
        5 to "버스", 6 to "기차", 7 to "트럭", 8 to "보트", 14 to "새",
        15 to "고양이", 16 to "강아지", 17 to "말", 18 to "양", 19 to "소",
        24 to "백팩", 26 to "가방", 39 to "병", 41 to "컵", 56 to "의자",
        57 to "소파", 60 to "테이블", 62 to "모니터", 63 to "노트북",
        64 to "마우스", 66 to "키보드", 67 to "스마트폰", 73 to "책"
    )
    fun nameFor(classId: Int): String = if (classId < 0) "타겟" else map[classId] ?: "객체#$classId"
}

data class TelemetrySnapshot(
    val uwStatus: TrackStatus = TrackStatus.STANDBY,
    val wideStatus: TrackStatus = TrackStatus.STANDBY,
    val teleStatus: TrackStatus = TrackStatus.STANDBY,
    val activeMainLens: LensRole = LensRole.WIDE,
    val recommendedMainLens: LensRole = LensRole.WIDE,
    val streamMode: Int = 4,
    val thermalStatus: Int = 0,
    val activeCamCount: Int = 0,
    val droppedFrames: Int = 0,
    val uwFps: Float = 0f,
    val wideFps: Float = 0f,
    val teleFps: Float = 0f,
    val inferLatencyMs: Float = 0f,
    val jniLatencyMs: Float = 0f,
    val targets: List<LockedTarget> = emptyList(),
    val primaryTrail: List<TrailPt> = emptyList(),
    val candidates: List<CandidateBox> = emptyList()
) {
    val hasTarget: Boolean get() = targets.isNotEmpty()

    companion object {
        fun fromDirectBuffer(buf: ByteBuffer): TelemetrySnapshot {
            buf.order(ByteOrder.LITTLE_ENDIAN)
            buf.rewind()

            // Header 0..12
            val sUw = TrackStatus.fromCode(buf.get().toInt() and 0xFF)
            val sWide = TrackStatus.fromCode(buf.get().toInt() and 0xFF)
            val sTele = TrackStatus.fromCode(buf.get().toInt() and 0xFF)
            val active = LensRole.fromId(buf.get().toInt() and 0xFF)
            val rec = LensRole.fromId(buf.get().toInt() and 0xFF)
            val streamMode = buf.get().toInt() and 0xFF
            val thermal = buf.get().toInt() and 0xFF
            val activeCamCount = buf.get().toInt() and 0xFF

            val targetLen = (buf.get().toInt() and 0xFF).coerceAtMost(4)
            val trailLen = (buf.get().toInt() and 0xFF).coerceAtMost(20)
            val candLen = (buf.get().toInt() and 0xFF).coerceAtMost(12)
            buf.get() // pad

            // 12..16
            val dropped = buf.int

            // 16..36
            val uwFps = buf.float
            val wideFps = buf.float
            val teleFps = buf.float
            val inferMs = buf.float
            val jniMs = buf.float

            val targets = ArrayList<LockedTarget>(targetLen)
            for (i in 0 until targetLen) {
                val slotId = buf.get().toInt() and 0xFF
                val depthSrc = DepthSource.fromCode(buf.get().toInt() and 0xFF)
                val classId = buf.short.toInt()
                val bbox = NormBBox(buf.float, buf.float, buf.float, buf.float)
                val distM = buf.float
                val speed = buf.float
                val az = buf.float
                val el = buf.float
                val conf = buf.float
                targets.add(
                    LockedTarget(
                        slotId = slotId,
                        classId = classId,
                        bbox = bbox,
                        distanceM = distM,
                        speedMps = speed,
                        azimuthDeg = az,
                        elevationDeg = el,
                        confidence = conf,
                        depthSource = depthSrc
                    )
                )
            }

            val trail = ArrayList<TrailPt>(trailLen)
            for (i in 0 until trailLen) {
                trail.add(TrailPt(buf.float, buf.float))
            }

            val candidates = ArrayList<CandidateBox>(candLen)
            for (i in 0 until candLen) {
                val cx = buf.float
                val cy = buf.float
                val w = buf.float
                val h = buf.float
                val cConf = buf.float
                val clsId = buf.float.toInt()
                val distM = buf.float
                val azDeg = buf.float
                candidates.add(CandidateBox(NormBBox(cx, cy, w, h), cConf, clsId, distM, azDeg))
            }

            return TelemetrySnapshot(
                uwStatus = sUw,
                wideStatus = sWide,
                teleStatus = sTele,
                activeMainLens = active,
                recommendedMainLens = rec,
                streamMode = streamMode,
                thermalStatus = thermal,
                activeCamCount = activeCamCount,
                droppedFrames = dropped,
                uwFps = uwFps,
                wideFps = wideFps,
                teleFps = teleFps,
                inferLatencyMs = inferMs,
                jniLatencyMs = jniMs,
                targets = targets,
                primaryTrail = trail,
                candidates = candidates
            )
        }
    }
}
