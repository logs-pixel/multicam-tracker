package com.example.multicamtracker.camera

import kotlin.math.abs

data class PhysicalFrameMeta(
    val timestampNs: Long,
    val lensRole: LensRole,
    val focusDistanceDiopters: Float,
    val afState: Int,
    val focalLengthMm: Float,
    val zoomRatio: Float,
    val cropLeft: Int,
    val cropTop: Int,
    val cropRight: Int,
    val cropBottom: Int
)

class MetadataRingBuffer(private val capacity: Int = 48) {
    private val buffer = arrayOfNulls<PhysicalFrameMeta>(capacity)
    private var writeIdx = 0
    private val lock = Any()

    fun put(meta: PhysicalFrameMeta) = synchronized(lock) {
        buffer[writeIdx] = meta
        writeIdx = (writeIdx + 1) % capacity
    }

    fun findMatch(
        role: LensRole,
        timestampNs: Long,
        maxToleranceNs: Long = 20_000_000L
    ): PhysicalFrameMeta? = synchronized(lock) {
        var best: PhysicalFrameMeta? = null
        var bestDiff = Long.MAX_VALUE
        for (i in 0 until capacity) {
            val item = buffer[i] ?: continue
            if (item.lensRole != role) continue
            val diff = abs(item.timestampNs - timestampNs)
            if (diff == 0L) return item
            if (diff < bestDiff && diff <= maxToleranceNs) {
                bestDiff = diff
                best = item
            }
        }
        best
    }

    fun clear() = synchronized(lock) {
        buffer.fill(null)
        writeIdx = 0
    }
}
