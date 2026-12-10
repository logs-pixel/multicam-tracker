package com.example.multicamtracker.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import com.example.multicamtracker.jni.TelemetrySnapshot
import kotlin.math.cos
import kotlin.math.sin

private val SkyTop = Color(0xFF080C14)
private val SkyHorizon = Color(0xFF151E2E)
private val GroundFar = Color(0xFF121926)
private val GroundNear = Color(0xFF1B2434)
private val AsphaltNear = Color(0xFF232E42)
private val AsphaltFar = Color(0xFF161F2F)
private val CurbColor = Color(0xFF334155)
private val TeslaBlue = Color(0xFF3B82F6)
private val TeslaCyan = Color(0xFF38BDF8)

private data class SmoothedActor(
    val key: String,
    var wx: Float,
    var wz: Float,
    val classId: Int,
    val slotId: Int, // 0 = 일반 감지, 1..4 = 다중 잠금 타겟
    val speedMps: Float
)

/**
 * 테슬라 FSD v13 스타일 하이퍼-리얼 3D 리얼리티뷰.
 * - 60fps 위치 보간(Lerp)으로 끊김 없는 부드러운 객체 이동
 * - 3면 방향성 광원 셰이딩(상단/전면/측면) + 바닥 소프트 그림자 + 대기 안개(Fog)
 * - 차량(승용·버스·트럭)·보행자·이륜차·사물 클래스별 실제 비율 3D 모델 생성
 * - 테슬라 블루 주행 경로 리본 + 내 차량(Ego Car) 3D 세단 모델 + 헤드라이트 빔
 * - 손가락 드래그로 3D 카메라 틸트(상하) & 오빗(좌우) 자유 조작
 */
@Composable
fun RealityViewCanvas(
    telemetry: TelemetrySnapshot,
    geofenceEnabled: Boolean,
    geofenceAlert: Boolean,
    pitchRad: Float,
    modifier: Modifier = Modifier
) {
    var tilt by remember { mutableFloatStateOf(0.52f) }   // 0.22(낮은 3인칭) ~ 0.92(탑뷰)
    var yawOffset by remember { mutableFloatStateOf(0f) } // -0.5 ~ +0.5 rad 좌우 회전
    var animTime by remember { mutableFloatStateOf(0f) }
    val actorMap = remember { mutableStateMapOf<String, SmoothedActor>() }

    // 60fps 애니메이션 및 객체 위치 부드러운 보간(Lerp)
    LaunchedEffect(Unit) {
        var lastNanos = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (lastNanos == 0L) 0.016f else ((now - lastNanos) / 1e9f).coerceIn(0.004f, 0.05f)
                lastNanos = now
                animTime = (animTime + dt) % 1000f
            }
        }
    }

    // 최신 텔레메트리 -> 스무딩 액터 맵 갱신
    LaunchedEffect(telemetry) {
        val activeKeys = HashSet<String>()

        // 1) 다중 잠금 타겟 (#1 ~ #4)
        telemetry.targets.forEach { t ->
            val key = "T_${t.slotId}"
            activeKeys.add(key)
            val dist = t.distanceM.coerceIn(1.3f, 26f)
            val az = Math.toRadians(t.azimuthDeg.toDouble())
            val tx = (dist * sin(az)).toFloat()
            val tz = (dist * cos(az)).toFloat().coerceAtLeast(1.3f)
            val prev = actorMap[key]
            if (prev == null) {
                actorMap[key] = SmoothedActor(key, tx, tz, t.classId, t.slotId, t.speedMps)
            } else {
                actorMap[key] = prev.copy(
                    wx = prev.wx * 0.65f + tx * 0.35f,
                    wz = prev.wz * 0.65f + tz * 0.35f,
                    classId = t.classId,
                    speedMps = t.speedMps
                )
            }
        }

        // 2) 일반 감지 객체 (잠긴 타겟과 겹치지 않는 객체들)
        telemetry.candidates.forEachIndexed { idx, c ->
            val key = "C_${c.classId}_$idx"
            val dist = c.distanceM.coerceIn(1.4f, 26f)
            val az = Math.toRadians(c.azimuthDeg.toDouble())
            val tx = (dist * sin(az)).toFloat()
            val tz = (dist * cos(az)).toFloat().coerceAtLeast(1.4f)

            val overlapsLocked = telemetry.targets.any { t ->
                val td = t.distanceM.coerceIn(1.3f, 26f)
                val taz = Math.toRadians(t.azimuthDeg.toDouble())
                val lwx = (td * sin(taz)).toFloat()
                val lwz = (td * cos(taz)).toFloat()
                kotlin.math.hypot(tx - lwx, tz - lwz) < 0.9f
            }
            if (!overlapsLocked) {
                activeKeys.add(key)
                val prev = actorMap[key]
                if (prev == null) {
                    actorMap[key] = SmoothedActor(key, tx, tz, c.classId, 0, 0f)
                } else {
                    actorMap[key] = prev.copy(
                        wx = prev.wx * 0.68f + tx * 0.32f,
                        wz = prev.wz * 0.68f + tz * 0.32f
                    )
                }
            }
        }

        val toRemove = actorMap.keys.filter { it !in activeKeys }
        toRemove.forEach { actorMap.remove(it) }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(SkyTop)
            .pointerInput(Unit) {
                detectDragGestures { _, drag ->
                    tilt = (tilt + drag.y * 0.0016f).coerceIn(0.22f, 0.92f)
                    yawOffset = (yawOffset + drag.x * 0.0022f).coerceIn(-0.48f, 0.48f)
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val horizonY = h * (0.26f + (1f - tilt) * 0.14f + (pitchRad * 0.035f).coerceIn(-0.05f, 0.05f))
            val camHeight = 2.4f + tilt * 4.8f
            val focal = w * 0.96f
            val cosY = cos(yawOffset)
            val sinY = sin(yawOffset)

            fun project3D(worldX: Float, worldY: Float, worldZ: Float): Offset? {
                // Ego 중심(z=2.0) 기준 좌우 오빗 회전
                val dz = worldZ - 2.0f
                val rx = worldX * cosY - dz * sinY
                val rz = (worldX * sinY + dz * cosY) + 2.0f
                if (rz < 0.55f) return null
                val sx = cx + (rx / rz) * focal
                val sy = horizonY + ((camHeight - worldY) / rz) * focal * 0.56f
                return Offset(sx, sy)
            }

            // 1) 하늘 & 지평선 대기 글로우 + 지면 그라데이션
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(SkyTop, SkyHorizon),
                    startY = 0f,
                    endY = horizonY
                ),
                topLeft = Offset.Zero,
                size = Size(w, horizonY)
            )
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(GroundFar, GroundNear),
                    startY = horizonY,
                    endY = h
                ),
                topLeft = Offset(0f, horizonY),
                size = Size(w, h - horizonY)
            )

            // 2) 입체 도로 표면 + 양쪽 연석(Curb)
            val roadW = 5.4f
            val rBL = project3D(-roadW, 0f, 1.0f)
            val rBR = project3D(roadW, 0f, 1.0f)
            val rTR = project3D(roadW, 0f, 30f)
            val rTL = project3D(-roadW, 0f, 30f)
            if (rBL != null && rBR != null && rTR != null && rTL != null) {
                val roadPath = Path().apply {
                    moveTo(rBL.x, rBL.y); lineTo(rBR.x, rBR.y); lineTo(rTR.x, rTR.y); lineTo(rTL.x, rTL.y); close()
                }
                drawPath(
                    path = roadPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(AsphaltFar, AsphaltNear),
                        startY = horizonY,
                        endY = h
                    )
                )
                // 좌우 입체 연석 라인
                drawLine(CurbColor, rBL, rTL, strokeWidth = 4f)
                drawLine(CurbColor, rBR, rTR, strokeWidth = 4f)
            }

            // 3) 동적 흐르는 차선 (내 차선 좌/우 -1.9m, +1.9m)
            val dashPhase = (animTime * 42f) % 44f
            listOf(-1.9f, 1.9f).forEach { lx ->
                val pNear = project3D(lx, 0.01f, 1.1f)
                val pFar = project3D(lx, 0.01f, 28f)
                if (pNear != null && pFar != null) {
                    drawLine(
                        color = Color(0x99CBD5E1),
                        start = pNear,
                        end = pFar,
                        strokeWidth = 2.6f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(22f, 22f), -dashPhase)
                    )
                }
            }

            // 4) 거리 기준선 (3m, 6m, 12m, 20m) - 미세한 반투명 아크
            listOf(3f, 6f, 12f, 20f).forEach { d ->
                val pL = project3D(-roadW, 0.01f, d)
                val pR = project3D(roadW, 0.01f, d)
                if (pL != null && pR != null) {
                    val fog = (1f - d / 26f).coerceIn(0.08f, 0.42f)
                    drawLine(Color(0xFFFFFFFF).copy(alpha = fog * 0.35f), pL, pR, strokeWidth = 1.2f)
                }
            }

            // 5) 테슬라 FSD 파란색 주행 경로 리본 (주 타겟 #1이 있으면 그쪽으로 자연스럽게 휨)
            val primaryActor = actorMap["T_1"]
            val pathEndX = primaryActor?.wx?.coerceIn(-4.2f, 4.2f) ?: 0f
            val pathEndZ = primaryActor?.wz?.coerceIn(3.5f, 16f) ?: 13f
            val pLeft0 = project3D(-0.72f, 0.02f, 2.2f)
            val pRight0 = project3D(0.72f, 0.02f, 2.2f)
            val pLeftMid = project3D(pathEndX * 0.45f - 0.55f, 0.02f, (2.2f + pathEndZ) * 0.5f)
            val pRightMid = project3D(pathEndX * 0.45f + 0.55f, 0.02f, (2.2f + pathEndZ) * 0.5f)
            val pLeftEnd = project3D(pathEndX - 0.32f, 0.02f, pathEndZ)
            val pRightEnd = project3D(pathEndX + 0.32f, 0.02f, pathEndZ)
            if (pLeft0 != null && pRight0 != null && pLeftMid != null && pRightMid != null && pLeftEnd != null && pRightEnd != null) {
                val ribbon = Path().apply {
                    moveTo(pLeft0.x, pLeft0.y)
                    quadraticTo(pLeftMid.x, pLeftMid.y, pLeftEnd.x, pLeftEnd.y)
                    lineTo(pRightEnd.x, pRightEnd.y)
                    quadraticTo(pRightMid.x, pRightMid.y, pRight0.x, pRight0.y)
                    close()
                }
                drawPath(
                    path = ribbon,
                    brush = Brush.verticalGradient(
                        colors = listOf(TeslaBlue.copy(alpha = 0.05f), TeslaBlue.copy(alpha = 0.42f)),
                        startY = pLeftEnd.y,
                        endY = pLeft0.y
                    )
                )
                // 중앙 리본 코어 라인
                val c0 = project3D(0f, 0.03f, 2.2f)
                val cMid = project3D(pathEndX * 0.45f, 0.03f, (2.2f + pathEndZ) * 0.5f)
                val cEnd = project3D(pathEndX, 0.03f, pathEndZ)
                if (c0 != null && cMid != null && cEnd != null) {
                    val centerPath = Path().apply {
                        moveTo(c0.x, c0.y)
                        quadraticTo(cMid.x, cMid.y, cEnd.x, cEnd.y)
                    }
                    drawPath(centerPath, color = TeslaCyan.copy(alpha = 0.85f), style = Stroke(width = 3.5f, cap = StrokeCap.Round))
                }
            }

            // 6) 지정 구역 경보(Geofence) 3D 바닥 구역
            if (geofenceEnabled) {
                val gfColor = if (geofenceAlert) Color(0xFFEF4444) else Color(0xFFF59E0B)
                val g1 = project3D(-2.3f, 0.03f, 2.8f)
                val g2 = project3D(2.3f, 0.03f, 2.8f)
                val g3 = project3D(2.3f, 0.03f, 8.8f)
                val g4 = project3D(-2.3f, 0.03f, 8.8f)
                if (g1 != null && g2 != null && g3 != null && g4 != null) {
                    val gfPath = Path().apply {
                        moveTo(g1.x, g1.y); lineTo(g2.x, g2.y); lineTo(g3.x, g3.y); lineTo(g4.x, g4.y); close()
                    }
                    drawPath(gfPath, color = gfColor.copy(alpha = if (geofenceAlert) 0.28f else 0.12f))
                    drawPath(gfPath, color = gfColor, style = Stroke(width = 3f))
                }
            }

            // 7) 실시간 감지된 모든 객체 (먼 객체부터 Painter's Algorithm 정렬 + 대기 안개 적용)
            val actors = actorMap.values.sortedByDescending { it.wz }
            actors.forEach { actor ->
                val fog = (1f - (actor.wz - 14f) / 16f).coerceIn(0.28f, 1.0f)
                val baseColor = if (actor.slotId > 0) slotColorFor(actor.slotId) else Color(0xFFCBD5E1)
                when {
                    actor.classId == 0 -> drawTeslaPedestrian(actor.wx, actor.wz, baseColor, actor.slotId > 0, fog, ::project3D)
                    actor.classId in listOf(2, 5, 7) -> drawTeslaVehicle(actor.wx, actor.wz, actor.classId, baseColor, actor.slotId > 0, fog, ::project3D)
                    actor.classId in listOf(1, 3) -> drawTeslaTwoWheeler(actor.wx, actor.wz, baseColor, actor.slotId > 0, fog, ::project3D)
                    else -> drawTeslaObjectBlock(actor.wx, actor.wz, baseColor, actor.slotId > 0, fog, ::project3D)
                }
            }

            // 8) 내 차량(Ego Tesla Sedan) + 전방 헤드라이트 소프트 빔
            drawEgoTeslaSedan(::project3D)
        }
    }
}

private fun DrawScope.drawTeslaVehicle(
    wx: Float,
    wz: Float,
    classId: Int,
    accent: Color,
    isLocked: Boolean,
    fog: Float,
    project: (Float, Float, Float) -> Offset?
) {
    val isLarge = classId == 5 || classId == 7 // 버스/트럭
    val hw = if (isLarge) 1.15f else 0.92f
    val hd = if (isLarge) 2.9f else 2.05f
    val bodyH = if (isLarge) 1.75f else 0.88f
    val roofH = if (isLarge) 2.55f else 1.46f

    // 바닥 소프트 그림자
    val shL = project(wx - hw * 1.15f, 0f, wz) ?: return
    val shR = project(wx + hw * 1.15f, 0f, wz) ?: return
    val shW = (shR.x - shL.x).coerceAtLeast(16f)
    drawOval(
        color = Color(0x88000000).copy(alpha = 0.55f * fog),
        topLeft = Offset(shL.x, shL.y - shW * 0.22f),
        size = Size(shW, shW * 0.44f)
    )
    if (isLocked) {
        drawOval(
            color = accent.copy(alpha = 0.85f * fog),
            topLeft = Offset(shL.x - 4f, shL.y - shW * 0.25f),
            size = Size(shW + 8f, shW * 0.50f),
            style = Stroke(width = 3f)
        )
    }

    // 하단 차체 3면 음영
    val b0 = project(wx - hw, 0.12f, wz - hd) ?: return
    val b1 = project(wx + hw, 0.12f, wz - hd) ?: return
    val b2 = project(wx + hw, 0.12f, wz + hd) ?: return
    val b3 = project(wx - hw, 0.12f, wz + hd) ?: return
    val m0 = project(wx - hw, bodyH, wz - hd) ?: return
    val m1 = project(wx + hw, bodyH, wz - hd) ?: return
    val m2 = project(wx + hw, bodyH, wz + hd) ?: return
    val m3 = project(wx - hw, bodyH, wz + hd) ?: return

    val topCol = if (isLocked) accent.copy(alpha = 0.85f * fog) else Color(0xFFE2E8F0).copy(alpha = 0.88f * fog)
    val frontCol = if (isLocked) accent.copy(alpha = 0.62f * fog) else Color(0xFF94A3B8).copy(alpha = 0.86f * fog)
    val sideCol = if (isLocked) accent.copy(alpha = 0.48f * fog) else Color(0xFF64748B).copy(alpha = 0.86f * fog)

    // 측면(카메라 위치에 따라 좌 또는 우측면 노출)
    if (wx > 0.1f) {
        drawQuad(b0, b3, m3, m0, sideCol)
    } else if (wx < -0.1f) {
        drawQuad(b1, b2, m2, m1, sideCol)
    }
    // 상단 보닛/바디 & 후면(정면)
    drawQuad(m0, m1, m2, m3, topCol)
    drawQuad(b0, b1, m1, m0, frontCol)

    // 상단 캐빈(유리창 틴팅)
    val cw = hw * 0.80f
    val cd = hd * 0.58f
    val r0 = project(wx - cw, roofH, wz - cd) ?: return
    val r1 = project(wx + cw, roofH, wz - cd) ?: return
    val r2 = project(wx + cw, roofH, wz + cd) ?: return
    val r3 = project(wx - cw, roofH, wz + cd) ?: return
    val glassCol = Color(0xFF1E293B).copy(alpha = 0.85f * fog)
    drawQuad(m0, m1, r1, r0, glassCol)
    drawQuad(r0, r1, r2, r3, topCol)

    // 빨간 테일라이트 바
    val tlL = project(wx - hw * 0.82f, bodyH * 0.68f, wz - hd)
    val tlR = project(wx - hw * 0.35f, bodyH * 0.68f, wz - hd)
    val trL = project(wx + hw * 0.35f, bodyH * 0.68f, wz - hd)
    val trR = project(wx + hw * 0.82f, bodyH * 0.68f, wz - hd)
    if (tlL != null && tlR != null && trL != null && trR != null) {
        drawLine(Color(0xFFEF4444).copy(alpha = fog), tlL, tlR, strokeWidth = 4.5f, cap = StrokeCap.Round)
        drawLine(Color(0xFFEF4444).copy(alpha = fog), trL, trR, strokeWidth = 4.5f, cap = StrokeCap.Round)
    }
}

private fun DrawScope.drawTeslaPedestrian(
    wx: Float,
    wz: Float,
    accent: Color,
    isLocked: Boolean,
    fog: Float,
    project: (Float, Float, Float) -> Offset?
) {
    val foot = project(wx, 0f, wz) ?: return
    val hip = project(wx, 0.88f, wz) ?: return
    val shoulder = project(wx, 1.44f, wz) ?: return
    val head = project(wx, 1.72f, wz) ?: return
    val scalePx = ((foot.y - head.y).coerceIn(18f, 160f))
    val col = if (isLocked) accent.copy(alpha = 0.95f * fog) else Color(0xFFE2E8F0).copy(alpha = 0.90f * fog)

    // 바닥 소프트 그림자 + 링
    drawOval(
        color = Color(0x88000000).copy(alpha = 0.55f * fog),
        topLeft = Offset(foot.x - scalePx * 0.24f, foot.y - scalePx * 0.08f),
        size = Size(scalePx * 0.48f, scalePx * 0.16f)
    )
    if (isLocked) {
        drawOval(
            color = accent.copy(alpha = 0.9f * fog),
            topLeft = Offset(foot.x - scalePx * 0.32f, foot.y - scalePx * 0.11f),
            size = Size(scalePx * 0.64f, scalePx * 0.22f),
            style = Stroke(width = 2.6f)
        )
    }

    // 다리 + 상체 실루엣
    val legSpan = scalePx * 0.09f
    drawLine(col.copy(alpha = col.alpha * 0.78f), Offset(foot.x - legSpan, foot.y), Offset(hip.x - legSpan * 0.5f, hip.y), strokeWidth = (scalePx * 0.08f).coerceIn(3f, 11f), cap = StrokeCap.Round)
    drawLine(col.copy(alpha = col.alpha * 0.78f), Offset(foot.x + legSpan, foot.y), Offset(hip.x + legSpan * 0.5f, hip.y), strokeWidth = (scalePx * 0.08f).coerceIn(3f, 11f), cap = StrokeCap.Round)
    drawLine(col, hip, shoulder, strokeWidth = (scalePx * 0.22f).coerceIn(7f, 28f), cap = StrokeCap.Round)
    drawCircle(color = col, radius = (scalePx * 0.11f).coerceIn(4f, 15f), center = head)
}

private fun DrawScope.drawTeslaTwoWheeler(
    wx: Float,
    wz: Float,
    accent: Color,
    isLocked: Boolean,
    fog: Float,
    project: (Float, Float, Float) -> Offset?
) {
    val foot = project(wx, 0f, wz) ?: return
    val top = project(wx, 1.45f, wz) ?: return
    val hPx = (foot.y - top.y).coerceIn(20f, 140f)
    val col = if (isLocked) accent.copy(alpha = 0.92f * fog) else Color(0xFF93C5FD).copy(alpha = 0.88f * fog)

    drawOval(
        color = Color(0x77000000).copy(alpha = 0.5f * fog),
        topLeft = Offset(foot.x - hPx * 0.26f, foot.y - hPx * 0.09f),
        size = Size(hPx * 0.52f, hPx * 0.18f)
    )
    drawLine(col, foot, Offset(top.x, top.y + hPx * 0.22f), strokeWidth = (hPx * 0.16f).coerceIn(6f, 22f), cap = StrokeCap.Round)
    drawCircle(color = col, radius = (hPx * 0.10f).coerceIn(4f, 13f), center = top)
}

private fun DrawScope.drawTeslaObjectBlock(
    wx: Float,
    wz: Float,
    accent: Color,
    isLocked: Boolean,
    fog: Float,
    project: (Float, Float, Float) -> Offset?
) {
    val hw = 0.40f
    val hd = 0.40f
    val bh = 0.85f
    val b0 = project(wx - hw, 0f, wz - hd) ?: return
    val b1 = project(wx + hw, 0f, wz - hd) ?: return
    val t0 = project(wx - hw, bh, wz - hd) ?: return
    val t1 = project(wx + hw, bh, wz - hd) ?: return
    val t2 = project(wx + hw, bh, wz + hd) ?: return
    val t3 = project(wx - hw, bh, wz + hd) ?: return

    val col = if (isLocked) accent else Color(0xFF94A3B8)
    drawQuad(b0, b1, t1, t0, col.copy(alpha = 0.52f * fog))
    drawQuad(t0, t1, t2, t3, col.copy(alpha = 0.78f * fog))
}

private fun DrawScope.drawEgoTeslaSedan(project: (Float, Float, Float) -> Offset?) {
    // 전방 듀얼 헤드라이트 소프트 빔
    val hlL = project(-0.62f, 0.35f, 2.2f)
    val hlR = project(0.62f, 0.35f, 2.2f)
    val beamFL = project(-2.4f, 0.02f, 8.5f)
    val beamFR = project(2.4f, 0.02f, 8.5f)
    if (hlL != null && hlR != null && beamFL != null && beamFR != null) {
        val beam = Path().apply {
            moveTo(hlL.x, hlL.y); lineTo(hlR.x, hlR.y); lineTo(beamFR.x, beamFR.y); lineTo(beamFL.x, beamFL.y); close()
        }
        drawPath(
            path = beam,
            brush = Brush.verticalGradient(
                colors = listOf(Color.Transparent, Color(0x33E0F2FE)),
                startY = beamFL.y,
                endY = hlL.y
            )
        )
    }

    // 차체 하단 + 상단 루프 (테슬라 세단 실루엣)
    val b0 = project(-0.88f, 0.10f, 0.75f) ?: return
    val b1 = project(0.88f, 0.10f, 0.75f) ?: return
    val b2 = project(0.84f, 0.10f, 2.25f) ?: return
    val b3 = project(-0.84f, 0.10f, 2.25f) ?: return

    val m0 = project(-0.86f, 0.72f, 0.80f) ?: return
    val m1 = project(0.86f, 0.72f, 0.80f) ?: return
    val m2 = project(0.80f, 0.65f, 2.22f) ?: return
    val m3 = project(-0.80f, 0.65f, 2.22f) ?: return

    val r0 = project(-0.66f, 1.22f, 1.05f) ?: return
    val r1 = project(0.66f, 1.22f, 1.05f) ?: return
    val r2 = project(0.64f, 1.20f, 1.82f) ?: return
    val r3 = project(-0.64f, 1.20f, 1.82f) ?: return

    // 그림자
    drawQuad(
        Offset(b0.x - 10f, b0.y + 8f),
        Offset(b1.x + 10f, b1.y + 8f),
        Offset(b2.x + 8f, b2.y + 4f),
        Offset(b3.x - 8f, b3.y + 4f),
        Color(0x88000000)
    )
    // 차체
    drawQuad(m0, m1, m2, m3, Color(0xFFE2E8F0))
    drawQuad(b0, b1, m1, m0, Color(0xFF94A3B8))
    // 후면/전면 유리 + 파노라마 루프
    drawQuad(m0, m1, r1, r0, Color(0xFF1E293B))
    drawQuad(r0, r1, r2, r3, Color(0xFF334155))
    // 테일라이트
    val tl = project(-0.74f, 0.52f, 0.78f)
    val tr = project(0.74f, 0.52f, 0.78f)
    if (tl != null && tr != null) {
        drawLine(Color(0xFFEF4444), tl, Offset(tl.x + (tr.x - tl.x) * 0.25f, tl.y), strokeWidth = 5f, cap = StrokeCap.Round)
        drawLine(Color(0xFFEF4444), Offset(tr.x - (tr.x - tl.x) * 0.25f, tr.y), tr, strokeWidth = 5f, cap = StrokeCap.Round)
    }
}

private fun DrawScope.drawQuad(p0: Offset, p1: Offset, p2: Offset, p3: Offset, color: Color) {
    val path = Path().apply {
        moveTo(p0.x, p0.y); lineTo(p1.x, p1.y); lineTo(p2.x, p2.y); lineTo(p3.x, p3.y); close()
    }
    drawPath(path, color = color)
}

fun slotColorFor(slotId: Int): Color = when (slotId) {
    1 -> Color(0xFF34D399) // #1 Emerald
    2 -> Color(0xFF38BDF8) // #2 Sky
    3 -> Color(0xFFFBBF24) // #3 Amber
    4 -> Color(0xFFF472B6) // #4 Rose
    else -> Color(0xFF34D399)
}
