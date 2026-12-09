package com.example.multicamtracker.camera

import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import kotlin.math.atan

enum class LensRole(val id: Int, val label: String) {
    ULTRA_WIDE(0, "UW"),
    WIDE(1, "WIDE"),
    TELE(2, "TELE");

    companion object {
        fun fromId(id: Int): LensRole = entries.firstOrNull { it.id == id } ?: WIDE
    }
}

data class PhysicalLensProfile(
    val physicalId: String,
    val role: LensRole,
    val focalLengthMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val equivalentFocalLength35mm: Float,
    val horizontalFovDeg: Float,
    val verticalFovDeg: Float,
    val intrinsicCalibration: FloatArray,
    val poseRotation: FloatArray,
    val poseTranslation: FloatArray,
    val activeArrayWidth: Int,
    val activeArrayHeight: Int,
    val sensorOrientation: Int,
    val minFocusDistanceDiopters: Float
)

data class LogicalCameraRig(
    val logicalId: String,
    val ultraWide: PhysicalLensProfile,
    val wide: PhysicalLensProfile,
    val tele: PhysicalLensProfile?
) {
    fun profileFor(role: LensRole): PhysicalLensProfile = when (role) {
        LensRole.ULTRA_WIDE -> ultraWide
        LensRole.WIDE -> wide
        LensRole.TELE -> tele ?: wide
    }
}

internal fun buildPhysicalProfile(
    physicalId: String,
    role: LensRole,
    chars: CameraCharacteristics
): PhysicalLensProfile {
    val focalMm = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        ?.firstOrNull() ?: 4.5f
    val sensorSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val sensorW = sensorSize?.width ?: 6.4f
    val sensorH = sensorSize?.height ?: 4.8f

    val activeArray: Rect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        ?: Rect(0, 0, 4000, 3000)
    val activeW = activeArray.width().coerceAtLeast(1)
    val activeH = activeArray.height().coerceAtLeast(1)

    val eq35mm = focalMm * (36.0f / sensorW)
    val hFov = Math.toDegrees(2.0 * atan((sensorW / (2.0 * focalMm)))).toFloat()
    val vFov = Math.toDegrees(2.0 * atan((sensorH / (2.0 * focalMm)))).toFloat()

    val rawIntrinsic = chars.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
    val intrinsic = if (rawIntrinsic != null && rawIntrinsic.size >= 5 && rawIntrinsic[0] > 0f) {
        rawIntrinsic.copyOf(5)
    } else {
        val fx = (focalMm / sensorW) * activeW
        val fy = (focalMm / sensorH) * activeH
        floatArrayOf(fx, fy, activeW * 0.5f, activeH * 0.5f, 0f)
    }

    val poseRot = chars.get(CameraCharacteristics.LENS_POSE_ROTATION)
        ?.takeIf { it.size >= 4 }?.copyOf(4)
        ?: floatArrayOf(0f, 0f, 0f, 1f)

    val poseTrans = chars.get(CameraCharacteristics.LENS_POSE_TRANSLATION)
        ?.takeIf { it.size >= 3 }?.copyOf(3)
        ?: floatArrayOf(0f, 0f, 0f)

    val orientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val minFocus = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

    return PhysicalLensProfile(
        physicalId = physicalId,
        role = role,
        focalLengthMm = focalMm,
        sensorWidthMm = sensorW,
        sensorHeightMm = sensorH,
        equivalentFocalLength35mm = eq35mm,
        horizontalFovDeg = hFov,
        verticalFovDeg = vFov,
        intrinsicCalibration = intrinsic,
        poseRotation = poseRot,
        poseTranslation = poseTrans,
        activeArrayWidth = activeW,
        activeArrayHeight = activeH,
        sensorOrientation = orientation,
        minFocusDistanceDiopters = minFocus
    )
}
