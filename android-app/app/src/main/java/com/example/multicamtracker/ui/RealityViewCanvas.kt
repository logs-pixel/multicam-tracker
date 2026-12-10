package com.example.multicamtracker.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import com.example.multicamtracker.jni.CocoLabels
import com.example.multicamtracker.jni.TelemetrySnapshot
import kotlin.math.cos
import kotlin.math.sin

private val RealityBgTop = Color(0xFF070C17)
private val RealityBgMid = Color(0xFF0E172A)
private val RealityBgBot = Color(0xFF152238)
private val RoadSurface = Color(0xFF1B2942)
private val GridLineColor = Color(0x4438BDF8)
private val LaneLineColor = Color(0x8860A5FA)
private val EgoCyan = Color(0xFF38BDF8)

/**
 * 테슬라 FSD 스타일 실시간 3D 리얼리티뷰.
 * 카메라로 실시간 감지되는 모든 객체(사람·차량·동물·사물)와 지형·도로 그리드·구역 경보를
 * 3D 원근 공간에 실시간으로 생성하여 시각화합니다.
 * 상하 드래그로 3D 카메라 틸트 각도를 조절할 수 있습니다.
 */
@Composable
fun RealityViewCanvas(
    telemetry: TelemetrySnapshot,
    geofenceEnabled: Boolean,
    geofenceAlert: Boolean,
    pitchRad: Float,
    modifier: Modifier = Modifier
) {
    var tiltFactor by remember { mutableFloatStateOf(0.55f) } // 0.25(낮은 3인칭) ~ 0.95(높은 탑뷰)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(RealityBgTop, RealityBgMid, RealityBgBot))
            )
            .pointerInput(Unit) {
                detectVerticalDragGestures { _, dragAmount ->
                    tiltFactor = (tiltFactor + dragAmount * 0.0018f).coerceIn(0.25f, 0.95f)
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val horizonY = h * (0.24f + (1f - tiltFactor) * 0.14f + (pitchRad * 0.04f).coerceIn(-0.06f, 0.06f))
            val camHeight = 2.6f + tiltFactor * 4.5f
            val focal = w * 0.95f

            fun project3D(worldX: Float, worldY: Float, worldZ: Float): Offset? {
                val z = worldZ.coerceAtLeast(0.6f)
                val sx = cx + (worldX / z) * focal
                val sy = horizonY + ((camHeight - worldY) / z) * focal * 0.58f
                return Offset(sx, sy)
            }

            // 1) 가상 지평선 & 상공 글로우
            drawLine(
                color = Color(0x6638BDF8),
                start = Offset(0f, horizonY),
                end = Offset(w, horizonY),
                strokeWidth = 1.5f
            )

            // 2) 가상 도로/지형 평면 (3차선 폭 -6m ~ +6m, 깊이 1m ~ 26m)
            val roadBL = project3D(-5.5f, 0f, 1.2f)
            val roadBR = project3D(5.5f, 0f, 1.2f)
            val roadTR = project3D(5.5f, 0f, 26f)
            val roadTL = project3D(-5.5f, 0f, 26f)
            if (roadBL != null && roadBR != null && roadTR != null && roadTL != null) {
                val roadPath = Path().apply {
                    moveTo(roadBL.x, roadBL.y)
                    lineTo(roadBR.x, roadBR.y)
                    lineTo(roadTR.x, roadTR.y)
                    lineTo(roadTL.x, roadTL.y)
                    close()
                }
                drawPath(roadPath, color = RoadSurface.copy(alpha = 0.72f))
            }

            // 3) 원근 지형 그리드 (가로 거리선: 2m, 4m, 6m, 10m, 15m, 20m, 25m)
            val depthSteps = listOf(2f, 4f, 6f, 8f, 10f, 14f, 18f, 24f)
            depthSteps.forEach { d ->
                val pL = project3D(-10f, 0f, d)
                val pR = project3D(10f, 0f, d)
                if (pL != null && pR != null) {
                    val alpha = (1f - d / 28f).coerceIn(0.15f, 0.75f)
                    drawLine(
                        color = GridLineColor.copy(alpha = alpha * 0.55f),
                        start = pL,
                        end = pR,
                        strokeWidth = if (d == 5f || d == 10f || d == 20f) 2f else 1.2f
                    )
                }
            }

            // 세로 차선/가이드 라인
            listOf(-5.5f, -2.0f, 2.0f, 5.5f).forEachIndexed { idx, lx ->
                val pNear = project3D(lx, 0f, 1.2f)
                val pFar = project3D(lx, 0f, 26f)
                if (pNear != null && pFar != null) {
                    val isInner = idx == 1 || idx == 2
                    drawLine(
                        color = if (isInner) LaneLineColor else GridLineColor,
                        start = pNear,
                        end = pFar,
                        strokeWidth = if (isInner) 2.5f else 1.5f,
                        pathEffect = if (isInner) PathEffect.dashPathEffect(floatArrayOf(18f, 14f), 0f) else null
                    )
                }
            }

            // 4) 카메라 시야각(FOV) 부채꼴 투영
            val egoOrigin = project3D(0f, 0f, 1.4f)
            val fovL = project3D(-7.5f, 0f, 14f)
            val fovR = project3D(7.5f, 0f, 14f)
            if (egoOrigin != null && fovL != null && fovR != null) {
                val cone = Path().apply {
                    moveTo(egoOrigin.x, egoOrigin.y)
                    lineTo(fovL.x, fovL.y)
                    lineTo(fovR.x, fovR.y)
                    close()
                }
                drawPath(cone, color = EgoCyan.copy(alpha = 0.08f))
            }

            // 5) 지정 구역 경보(Geofence) 3D 바닥 구역 투영
            if (geofenceEnabled) {
                val gfColor = if (geofenceAlert) Color(0xFFEF4444) else Color(0xFFF59E0B)
                val g1 = project3D(-2.4f, 0.02f, 2.5f)
                val g2 = project3D(2.4f, 0.02f, 2.5f)
                val g3 = project3D(2.4f, 0.02f, 8.5f)
                val g4 = project3D(-2.4f, 0.02f, 8.5f)
                if (g1 != null && g2 != null && g3 != null && g4 != null) {
                    val gfPath = Path().apply {
                        moveTo(g1.x, g1.y); lineTo(g2.x, g2.y); lineTo(g3.x, g3.y); lineTo(g4.x, g4.y); close()
                    }
                    drawPath(gfPath, color = gfColor.copy(alpha = if (geofenceAlert) 0.28f else 0.14f))
                    drawPath(gfPath, color = gfColor, style = Stroke(width = 3f))
                }
            }

            // 6) 실시간 감지된 주변 객체들 (먼 객체부터 Painter's Algorithm 정렬 렌더링)
            val sortedCandidates = telemetry.candidates.sortedByDescending { it.distanceM }
            sortedCandidates.forEach { cand ->
                val dist = cand.distanceM.coerceIn(1.2f, 24f)
                val azRad = Math.toRadians(cand.azimuthDeg.toDouble())
                val wx = (dist * sin(azRad)).toFloat()
                val wz = (dist * cos(azRad)).toFloat().coerceAtLeast(1.2f)
                drawRealityObject3D(
                    wx = wx,
                    wz = wz,
                    classId = cand.classId,
                    color = Color(0xFF94A3B8),
                    isLocked = false,
                    project = ::project3D
                )
            }

            // 7) 다중 잠금 타겟 (#1 ~ #4) 강조 3D 입체 모델 + 연결 경로선
            val sortedTargets = telemetry.targets.sortedByDescending { it.distanceM }
            sortedTargets.forEach { t ->
                val dist = t.distanceM.coerceIn(1.2f, 24f)
                val azRad = Math.toRadians(t.azimuthDeg.toDouble())
                val wx = (dist * sin(azRad)).toFloat()
                val wz = (dist * cos(azRad)).toFloat().coerceAtLeast(1.2f)
                val slotColor = slotColorFor(t.slotId)

                // 내 위치 -> 타겟 거리 연결 점선
                val targetFoot = project3D(wx, 0f, wz)
                if (egoOrigin != null && targetFoot != null) {
                    drawLine(
                        color = slotColor.copy(alpha = 0.65f),
                        start = egoOrigin,
                        end = targetFoot,
                        strokeWidth = 2.5f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 8f), 0f)
                    )
                }

                drawRealityObject3D(
                    wx = wx,
                    wz = wz,
                    classId = t.classId,
                    color = slotColor,
                    isLocked = true,
                    project = ::project3D
                )
            }

            // 8) 내 기기(Ego Vehicle / 나) 3D 마커
            drawEgoVehicle3D(::project3D)
        }
    }
}

private fun DrawScope.drawRealityObject3D(
    wx: Float,
    wz: Float,
    classId: Int,
    color: Color,
    isLocked: Boolean,
    project: (Float, Float, Float) -> Offset?
) {
    val isPerson = classId == 0
    val isVehicle = classId in 1..8

    val halfW = when {
        isVehicle -> 0.95f
        isPerson -> 0.34f
        else -> 0.42f
    }
    val halfD = when {
        isVehicle -> 1.85f
        isPerson -> 0.34f
        else -> 0.42f
    }
    val objH = when {
        isVehicle -> 1.48f
        isPerson -> 1.72f
        else -> 0.95f
    }

    // 바닥 그림자 & 4 모서리
    val b0 = project(wx - halfW, 0f, wz - halfD) ?: return
    val b1 = project(wx + halfW, 0f, wz - halfD) ?: return
    val b2 = project(wx + halfW, 0f, wz + halfD) ?: return
    val b3 = project(wx - halfW, 0f, wz + halfD) ?: return

    val t0 = project(wx - halfW, objH, wz - halfD) ?: return
    val t1 = project(wx + halfW, objH, wz - halfD) ?: return
    val t2 = project(wx + halfW, objH, wz + halfD) ?: return
    val t3 = project(wx - halfW, objH, wz + halfD) ?: return

    // 바닥 링 / 그림자
    val footPath = Path().apply {
        moveTo(b0.x, b0.y); lineTo(b1.x, b1.y); lineTo(b2.x, b2.y); lineTo(b3.x, b3.y); close()
    }
    drawPath(footPath, color = Color(0x66000000))
    if (isLocked) {
        drawPath(footPath, color = color, style = Stroke(width = 3f))
    }

    // 정면/상단 채움 (입체 블록 느낌)
    val frontFace = Path().apply {
        moveTo(b0.x, b0.y); lineTo(b1.x, b1.y); lineTo(t1.x, t1.y); lineTo(t0.x, t0.y); close()
    }
    val topFace = Path().apply {
        moveTo(t0.x, t0.y); lineTo(t1.x, t1.y); lineTo(t2.x, t2.y); lineTo(t3.x, t3.y); close()
    }
    drawPath(frontFace, color = color.copy(alpha = if (isLocked) 0.42f else 0.28f))
    drawPath(topFace, color = color.copy(alpha = if (isLocked) 0.62f else 0.40f))

    // 와이어프레임 모서리
    val strokeW = if (isLocked) 2.8f else 1.6f
    val wireColor = color.copy(alpha = if (isLocked) 0.95f else 0.72f)
    drawLine(wireColor, b0, b1, strokeW)
    drawLine(wireColor, b1, b2, strokeW)
    drawLine(wireColor, b2, b3, strokeW)
    drawLine(wireColor, b3, b0, strokeW)
    drawLine(wireColor, t0, t1, strokeW)
    drawLine(wireColor, t1, t2, strokeW)
    drawLine(wireColor, t2, t3, strokeW)
    drawLine(wireColor, t3, t0, strokeW)
    drawLine(wireColor, b0, t0, strokeW)
    drawLine(wireColor, b1, t1, strokeW)
    drawLine(wireColor, b2, t2, strokeW)
    drawLine(wireColor, b3, t3, strokeW)

    // 사람이면 머리 구체 추가
    if (isPerson) {
        val headCenter = project(wx, objH + 0.24f, wz)
        if (headCenter != null) {
            val headR = ((b1.x - b0.x) * 0.28f).coerceIn(5f, 22f)
            drawCircle(color = color.copy(alpha = 0.85f), radius = headR, center = headCenter)
        }
    }
    // 차량이면 후미등/전조등 라인 추가
    if (isVehicle) {
        val lightL = project(wx - halfW * 0.7f, objH * 0.42f, wz - halfD)
        val lightR = project(wx + halfW * 0.7f, objH * 0.42f, wz - halfD)
        if (lightL != null && lightR != null) {
            drawLine(Color(0xFFEF4444), lightL, lightR, strokeWidth = 4f)
        }
    }
}

private fun DrawScope.drawEgoVehicle3D(project: (Float, Float, Float) -> Offset?) {
    val fl = project(-0.85f, 0f, 1.9f) ?: return
    val fr = project(0.85f, 0f, 1.9f) ?: return
    val br = project(0.95f, 0f, 0.9f) ?: return
    val bl = project(-0.95f, 0f, 0.9f) ?: return
    val roof = project(0f, 0.65f, 1.35f) ?: return

    val body = Path().apply {
        moveTo(fl.x, fl.y); lineTo(fr.x, fr.y); lineTo(br.x, br.y); lineTo(bl.x, bl.y); close()
    }
    drawPath(body, color = EgoCyan.copy(alpha = 0.35f))
    drawPath(body, color = EgoCyan, style = Stroke(width = 3f))
    drawLine(EgoCyan, fl, roof, 2f)
    drawLine(EgoCyan, fr, roof, 2f)
    drawLine(EgoCyan, bl, roof, 2f)
    drawLine(EgoCyan, br, roof, 2f)
}

fun slotColorFor(slotId: Int): Color = when (slotId) {
    1 -> Color(0xFF22C55E) // #1 Green
    2 -> Color(0xFF38BDF8) // #2 Cyan
    3 -> Color(0xFFF59E0B) // #3 Amber
    4 -> Color(0xFFF472B6) // #4 Pink
    else -> Color(0xFF22C55E)
}
