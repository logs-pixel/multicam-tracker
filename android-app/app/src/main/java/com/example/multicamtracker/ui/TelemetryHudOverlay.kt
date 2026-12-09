package com.example.multicamtracker.ui

import android.os.PowerManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.multicamtracker.camera.LensRole
import com.example.multicamtracker.jni.TelemetrySnapshot
import com.example.multicamtracker.jni.TrackStatus
import java.util.Locale

private val HudPanelBg = Color(0x990A101B)
private val HudBorder = Color(0x55475569)
private val AccentCyan = Color(0xFF38BDF8)
private val StatusGreen = Color(0xFF22C55E)
private val StatusAmber = Color(0xFFF59E0B)
private val StatusRed = Color(0xFFEF4444)
private val StatusSlate = Color(0xFF94A3B8)

@Composable
fun TelemetryHudOverlay(
    telemetry: TelemetrySnapshot,
    autoLensSwitch: Boolean,
    errorMessage: String?,
    onSelectAuto: () -> Unit,
    onSelectLens: (LensRole) -> Unit,
    onClearTarget: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        // 1) 바운딩 박스 + 궤적(Trail) + 중앙 십자선 Canvas
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w * 0.5f
            val cy = h * 0.5f

            // 중앙 조준 십자선
            val crossColor = Color(0x66FFFFFF)
            drawLine(crossColor, Offset(cx - 18f, cy), Offset(cx + 18f, cy), strokeWidth = 1.5f)
            drawLine(crossColor, Offset(cx, cy - 18f), Offset(cx, cy + 18f), strokeWidth = 1.5f)

            if (telemetry.hasTarget) {
                // 이동 궤적(Trail)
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
                        color = AccentCyan.copy(alpha = 0.75f),
                        style = Stroke(width = 3f, cap = StrokeCap.Round)
                    )
                }

                // 타겟 바운딩 박스 (코너 브래킷)
                val b = telemetry.mainBox
                val left = (b.cx - b.w * 0.5f) * w
                val top = (b.cy - b.h * 0.5f) * h
                val right = (b.cx + b.w * 0.5f) * w
                val bottom = (b.cy + b.h * 0.5f) * h
                val corner = minOf(right - left, bottom - top) * 0.22f
                val boxColor = if (telemetry.confidence >= 0.5f) StatusGreen else StatusAmber

                // 4개 모서리 브래킷
                val sw = 4f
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

        // 2) 상단 바: 렌즈별 상태 배지 + 스트림 모드 + 발열 상태
        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HudPanelBg, RoundedCornerShape(10.dp))
                    .border(1.dp, HudBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    LensBadge("UW", telemetry.uwStatus, isMain = false)
                    LensBadge("WIDE", telemetry.wideStatus, isMain = telemetry.activeMainLens == LensRole.WIDE)
                    LensBadge("TELE", telemetry.teleStatus, isMain = telemetry.activeMainLens == LensRole.TELE)
                }
                Text(
                    text = if (telemetry.streamMode == 3) "3-STRM" else "2-STRM",
                    color = if (telemetry.streamMode == 3) AccentCyan else StatusAmber,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace
                )
            }

            errorMessage?.let { msg ->
                Text(
                    text = msg,
                    color = Color.White,
                    fontSize = 12.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(StatusRed.copy(alpha = 0.85f), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                )
            }
        }

        // 3) 하단 텔레메트리 패널 + 렌즈 제어 버튼
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // 타겟 텔레메트리 카드
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HudPanelBg, RoundedCornerShape(10.dp))
                    .border(1.dp, HudBorder, RoundedCornerShape(10.dp))
                    .padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                MetricCell(
                    label = "거리 (${telemetry.depthSource.label})",
                    value = if (telemetry.hasTarget) String.format(Locale.US, "%.1f m", telemetry.distanceM) else "--"
                )
                MetricCell(
                    label = "속도",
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

            // 시스템 성능 지표 바
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HudPanelBg, RoundedCornerShape(10.dp))
                    .border(1.dp, HudBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "FPS UW:%.0f W:%.0f T:%.0f | Rust:%.1fms JNI:%.1fms Drop:%d",
                        telemetry.uwFps,
                        telemetry.wideFps,
                        telemetry.teleFps,
                        telemetry.inferLatencyMs,
                        telemetry.jniLatencyMs,
                        telemetry.droppedFrames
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

            // 하단 제어 버튼 (AUTO / WIDE / TELE / 타겟 해제)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
                }

                if (telemetry.hasTarget) {
                    ControlChip("타겟 해제", selected = false, accent = StatusRed, onClick = onClearTarget)
                } else {
                    Text(
                        text = "화면을 터치해 타겟 지정",
                        color = Color(0xCCFFFFFF),
                        fontSize = 12.sp,
                        modifier = Modifier
                            .background(HudPanelBg, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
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
            .padding(horizontal = 7.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(text = name, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Text(
            text = status.label,
            color = dotColor,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace
        )
    }
}

@Composable
private fun MetricCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(text = label, color = StatusSlate, fontSize = 10.sp)
        Text(
            text = value,
            color = Color.White,
            fontSize = 14.sp,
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
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .background(if (selected) accent else HudPanelBg, RoundedCornerShape(8.dp))
            .border(1.dp, if (selected) accent else HudBorder, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp)
    )
}

private fun thermalLabel(status: Int): String = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> "THERM:OK"
    PowerManager.THERMAL_STATUS_LIGHT -> "THERM:LIGHT"
    PowerManager.THERMAL_STATUS_MODERATE -> "THERM:MOD"
    PowerManager.THERMAL_STATUS_SEVERE -> "THERM:SEVERE"
    PowerManager.THERMAL_STATUS_CRITICAL,
    PowerManager.THERMAL_STATUS_EMERGENCY,
    PowerManager.THERMAL_STATUS_SHUTDOWN -> "THERM:CRIT"
    else -> "THERM:OK"
}

private fun thermalColor(status: Int): Color = when {
    status >= PowerManager.THERMAL_STATUS_SEVERE -> StatusRed
    status >= PowerManager.THERMAL_STATUS_MODERATE -> StatusAmber
    else -> StatusGreen
}
