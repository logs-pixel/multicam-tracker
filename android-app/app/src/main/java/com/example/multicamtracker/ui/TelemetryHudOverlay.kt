package com.example.multicamtracker.ui

import android.os.PowerManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.multicamtracker.camera.LensRole
import com.example.multicamtracker.jni.ClassFilter
import com.example.multicamtracker.jni.CocoLabels
import com.example.multicamtracker.jni.TelemetrySnapshot
import com.example.multicamtracker.jni.TrackStatus
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

private val HudPanelBg = Color(0xB30A101B)
private val HudBorder = Color(0x55475569)
private val AccentCyan = Color(0xFF38BDF8)
private val StatusGreen = Color(0xFF22C55E)
private val StatusAmber = Color(0xFFF59E0B)
private val StatusRed = Color(0xFFEF4444)
private val StatusSlate = Color(0xFF94A3B8)
private val LeadViolet = Color(0xFFA78BFA)

/**
 * 3:4 프리뷰 컨테이너 위에 1:1 좌표로 겹쳐지는 추적 Canvas.
 * 후보 박스, 타겟 모서리 브래킷, 이동 궤적(Trail), 0.8초 뒤 예측 리드 포인트를 그립니다.
 */
@Composable
fun TrackingCanvasOverlay(
    telemetry: TelemetrySnapshot,
    showLeadPoint: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.5f

        // 중앙 조준 십자선
        val crossColor = Color(0x66FFFFFF)
        drawLine(crossColor, Offset(cx - 18f, cy), Offset(cx + 18f, cy), strokeWidth = 1.5f)
        drawLine(crossColor, Offset(cx, cy - 18f), Offset(cx, cy + 18f), strokeWidth = 1.5f)

        // YOLOv8 640 실시간 탐지 후보 박스
        val candAlpha = if (telemetry.hasTarget) 0.25f else 0.60f
        telemetry.candidates.forEach { cand ->
            val b = cand.bbox
            val left = (b.cx - b.w * 0.5f) * w
            val top = (b.cy - b.h * 0.5f) * h
            drawRect(
                color = AccentCyan.copy(alpha = candAlpha),
                topLeft = Offset(left, top),
                size = Size(b.w * w, b.h * h),
                style = Stroke(width = 2.2f)
            )
        }

        if (telemetry.hasTarget) {
            // 이동 궤적 (Trail)
            if (telemetry.trail.size >= 2) {
                val path = Path().apply {
                    val first = telemetry.trail.first()
                    moveTo(first.x * w, first.y * h)
                    telemetry.trail.drop(1).forEach { pt ->
                        lineTo(pt.x * w, pt.y * h)
                    }
                }
                drawPath(
                    path = path,
                    color = AccentCyan.copy(alpha = 0.85f),
                    style = Stroke(width = 3.5f, cap = StrokeCap.Round)
                )
            }

            val b = telemetry.mainBox
            val targetCenter = Offset(b.cx * w, b.cy * h)

            // 0.8초 뒤 예측 리드 포인트 (점선 + 다이아몬드)
            if (showLeadPoint) {
                val lead = telemetry.predictedLeadPt
                val leadOffset = Offset(lead.x * w, lead.y * h)
                val distPx = kotlin.math.hypot(leadOffset.x - targetCenter.x, leadOffset.y - targetCenter.y)
                if (distPx > 12f) {
                    drawLine(
                        color = LeadViolet.copy(alpha = 0.9f),
                        start = targetCenter,
                        end = leadOffset,
                        strokeWidth = 2.5f,
                        pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f), 0f)
                    )
                    val r = 10f
                    val diamond = Path().apply {
                        moveTo(leadOffset.x, leadOffset.y - r)
                        lineTo(leadOffset.x + r, leadOffset.y)
                        lineTo(leadOffset.x, leadOffset.y + r)
                        lineTo(leadOffset.x - r, leadOffset.y)
                        close()
                    }
                    drawPath(diamond, color = LeadViolet, style = Stroke(width = 2.5f))
                }
            }

            val left = (b.cx - b.w * 0.5f) * w
            val top = (b.cy - b.h * 0.5f) * h
            val right = (b.cx + b.w * 0.5f) * w
            val bottom = (b.cy + b.h * 0.5f) * h
            val corner = minOf(right - left, bottom - top) * 0.24f
            val boxColor = if (telemetry.confidence >= 0.45f) StatusGreen else StatusAmber

            drawRect(
                color = boxColor.copy(alpha = 0.25f),
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
                style = Stroke(width = 1.5f)
            )
            val sw = 5.5f
            drawLine(boxColor, Offset(left, top), Offset(left + corner, top), sw)
            drawLine(boxColor, Offset(left, top), Offset(left, top + corner), sw)
            drawLine(boxColor, Offset(right, top), Offset(right - corner, top), sw)
            drawLine(boxColor, Offset(right, top), Offset(right, top + corner), sw)
            drawLine(boxColor, Offset(left, bottom), Offset(left + corner, bottom), sw)
            drawLine(boxColor, Offset(left, bottom), Offset(left, bottom - corner), sw)
            drawLine(boxColor, Offset(right, bottom), Offset(right - corner, bottom), sw)
            drawLine(boxColor, Offset(right, bottom), Offset(right, bottom - corner), sw)
        }
    }
}

/**
 * 상단/하단 프로 텔레메트리 HUD + 탑뷰 레이더 미니맵 + 클래스 필터 + CSV 기록 제어
 */
@Composable
fun TelemetryHudOverlay(
    telemetry: TelemetrySnapshot,
    autoLensSwitch: Boolean,
    classFilter: ClassFilter,
    showRadar: Boolean,
    showLeadPoint: Boolean,
    isRecording: Boolean,
    recordedSamples: Int,
    statusBanner: String?,
    errorMessage: String?,
    onSelectAuto: () -> Unit,
    onSelectLens: (LensRole) -> Unit,
    onSelectFilter: (ClassFilter) -> Unit,
    onToggleRadar: () -> Unit,
    onToggleLead: () -> Unit,
    onToggleRecording: () -> Unit,
    onClearTarget: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        // 1) 상단 바: 3개 물리 렌즈 상태 + 활성 카메라 수 + 클래스 필터
        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HudPanelBg, RoundedCornerShape(10.dp))
                    .border(1.dp, HudBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    LensBadge("UW", telemetry.uwStatus, isMain = false)
                    LensBadge("WIDE", telemetry.wideStatus, isMain = telemetry.activeMainLens == LensRole.WIDE)
                    LensBadge("TELE", telemetry.teleStatus, isMain = telemetry.activeMainLens == LensRole.TELE)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${telemetry.activeCamCount}/3 CAM",
                        color = if (telemetry.activeCamCount >= 3) StatusGreen else StatusAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "640:${telemetry.candidates.size}",
                        color = AccentCyan,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "${telemetry.streamMode}S",
                        color = if (telemetry.streamMode >= 3) StatusGreen else StatusAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }

            // 클래스 필터 칩
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ClassFilter.entries.forEach { filter ->
                    val selected = classFilter == filter
                    Text(
                        text = filter.label,
                        color = if (selected) Color(0xFF0A101B) else Color(0xFFE2E8F0),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .background(
                                if (selected) AccentCyan else HudPanelBg,
                                RoundedCornerShape(999.dp)
                            )
                            .border(
                                1.dp,
                                if (selected) AccentCyan else HudBorder,
                                RoundedCornerShape(999.dp)
                            )
                            .clickable { onSelectFilter(filter) }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            statusBanner?.let { msg ->
                Text(
                    text = msg,
                    color = Color.White,
                    fontSize = 11.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xCC1E3A8A), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                )
            }

            errorMessage?.let { msg ->
                Text(
                    text = msg,
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(StatusRed.copy(alpha = 0.88f), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                )
            }
        }

        // 2) 우측 상단 탑뷰 레이더 미니맵
        if (showRadar) {
            RadarMiniMap(
                telemetry = telemetry,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 92.dp, end = 12.dp)
            )
        }

        // 3) 하단 텔레메트리 패널 + 제어 바
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HudPanelBg, RoundedCornerShape(10.dp))
                    .border(1.dp, HudBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricCell(
                    label = if (telemetry.hasTarget) {
                        "${CocoLabels.nameFor(telemetry.targetClassId)} (${telemetry.depthSource.label})"
                    } else "거리",
                    value = if (telemetry.hasTarget) String.format(Locale.US, "%.1f m", telemetry.distanceM) else "--"
                )
                MetricCell(
                    label = "속도(자이로보정)",
                    value = if (telemetry.hasTarget) String.format(Locale.US, "%.1f m/s", telemetry.speedMps) else "--"
                )
                MetricCell(
                    label = "편차 (Az/El)",
                    value = if (telemetry.hasTarget) {
                        String.format(Locale.US, "%+.1f°/%+.1f°", telemetry.azimuthDeg, telemetry.elevationDeg)
                    } else "--"
                )
                MetricCell(
                    label = "신뢰도",
                    value = if (telemetry.hasTarget) "${(telemetry.confidence * 100).toInt()}%" else "--"
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HudPanelBg, RoundedCornerShape(10.dp))
                    .border(1.dp, HudBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "FPS UW:%.0f W:%.0f T:%.0f | AI:%.0fms JNI:%.1fms",
                        telemetry.uwFps,
                        telemetry.wideFps,
                        telemetry.teleFps,
                        telemetry.inferLatencyMs,
                        telemetry.jniLatencyMs
                    ),
                    color = Color(0xFFE2E8F0),
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = thermalLabel(telemetry.thermalStatus),
                    color = thermalColor(telemetry.thermalStatus),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }

            // 제어 바
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ControlChip("AUTO", selected = autoLensSwitch, onClick = onSelectAuto)
                ControlChip(
                    "WIDE",
                    selected = !autoLensSwitch && telemetry.activeMainLens == LensRole.WIDE,
                    onClick = { onSelectLens(LensRole.WIDE) }
                )
                ControlChip(
                    "TELE",
                    selected = !autoLensSwitch && telemetry.activeMainLens == LensRole.TELE,
                    onClick = { onSelectLens(LensRole.TELE) }
                )
                ControlChip("레이더", selected = showRadar, accent = AccentCyan, onClick = onToggleRadar)
                ControlChip("예측선", selected = showLeadPoint, accent = LeadViolet, onClick = onToggleLead)
                ControlChip(
                    label = if (isRecording) "REC ${recordedSamples}" else "CSV기록",
                    selected = isRecording,
                    accent = StatusRed,
                    onClick = onToggleRecording
                )
                if (telemetry.hasTarget) {
                    ControlChip("해제", selected = false, accent = StatusRed, onClick = onClearTarget)
                }
            }
        }
    }
}

@Composable
private fun RadarMiniMap(
    telemetry: TelemetrySnapshot,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .size(width = 104.dp, height = 112.dp)
            .background(HudPanelBg, RoundedCornerShape(10.dp))
            .border(1.dp, HudBorder, RoundedCornerShape(10.dp))
            .padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = "RADAR 20m",
            color = StatusSlate,
            fontSize = 8.sp,
            fontFamily = FontFamily.Monospace
        )
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val origin = Offset(w * 0.5f, h - 6f)
            val maxR = minOf(w * 0.48f, h - 10f)

            // 동심원 (5m, 10m, 20m)
            listOf(0.25f, 0.5f, 1.0f).forEach { frac ->
                drawCircle(
                    color = Color(0x4438BDF8),
                    radius = maxR * frac,
                    center = origin,
                    style = Stroke(width = 1f)
                )
            }
            // 정면 기준선
            drawLine(Color(0x55FFFFFF), origin, Offset(origin.x, origin.y - maxR), strokeWidth = 1f)

            // 타겟 위치 플롯
            if (telemetry.hasTarget && telemetry.distanceM > 0.1f) {
                val r = (telemetry.distanceM.coerceIn(0.5f, 20f) / 20f) * maxR
                val azRad = Math.toRadians(telemetry.azimuthDeg.toDouble())
                val tx = origin.x + (r * sin(azRad)).toFloat()
                val ty = origin.y - (r * cos(azRad)).toFloat()
                drawLine(StatusGreen.copy(alpha = 0.6f), origin, Offset(tx, ty), strokeWidth = 1.5f)
                drawCircle(color = StatusGreen, radius = 5f, center = Offset(tx, ty))
            }
        }
    }
}

@Composable
private fun LensBadge(name: String, status: TrackStatus, isMain: Boolean) {
    val dotColor = when (status) {
        TrackStatus.LOCKED -> StatusGreen
        TrackStatus.ASSIST -> AccentCyan
        TrackStatus.SEARCHING -> StatusAmber
        TrackStatus.LOST -> StatusRed
        TrackStatus.STANDBY -> StatusSlate
    }
    Row(
        modifier = Modifier
            .background(if (isMain) Color(0x3338BDF8) else Color(0x22FFFFFF), RoundedCornerShape(6.dp))
            .border(1.dp, if (isMain) AccentCyan else Color.Transparent, RoundedCornerShape(6.dp))
            .padding(horizontal = 5.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(text = name, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
        Text(
            text = status.label.take(4),
            color = dotColor,
            fontSize = 9.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun MetricCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(text = label, color = StatusSlate, fontSize = 9.sp)
        Text(
            text = value,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun ControlChip(
    label: String,
    selected: Boolean,
    accent: Color = AccentCyan,
    onClick: () -> Unit
) {
    Text(
        text = label,
        color = if (selected) Color(0xFF0A101B) else Color.White,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .background(if (selected) accent else HudPanelBg, RoundedCornerShape(8.dp))
            .border(1.dp, if (selected) accent else HudBorder, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
    )
}

private fun thermalLabel(status: Int): String = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> "OK"
    PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
    PowerManager.THERMAL_STATUS_MODERATE -> "MOD"
    PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
    PowerManager.THERMAL_STATUS_CRITICAL,
    PowerManager.THERMAL_STATUS_EMERGENCY,
    PowerManager.THERMAL_STATUS_SHUTDOWN -> "CRIT"
    else -> "OK"
}

private fun thermalColor(status: Int): Color = when {
    status >= PowerManager.THERMAL_STATUS_SEVERE -> StatusRed
    status >= PowerManager.THERMAL_STATUS_MODERATE -> StatusAmber
    else -> StatusGreen
}
