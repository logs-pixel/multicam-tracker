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

private val HudPanelBg = Color(0xB80A101B)
private val HudBorder = Color(0x55475569)
private val AccentCyan = Color(0xFF38BDF8)
private val StatusGreen = Color(0xFF22C55E)
private val StatusAmber = Color(0xFFF59E0B)
private val StatusRed = Color(0xFFEF4444)
private val StatusSlate = Color(0xFF94A3B8)

/**
 * 3:4 프리뷰 컨테이너 위에 1:1 좌표로 겹쳐지는 추적 Canvas.
 * - 다중 타겟(#1~#4) 동시 바운딩 박스(2D 또는 AR 3D 큐브)
 * - AR 지상 투영 원근 그리드
 * - 지정 구역 경보(Virtual Geofence) 사각 영역 + 침입/이탈 빨간 플래시 테두리
 */
@Composable
fun TrackingCanvasOverlay(
    telemetry: TelemetrySnapshot,
    ar3dEnabled: Boolean,
    geofenceEnabled: Boolean,
    geofenceAlert: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.5f

        // 1) AR 지상 투영 원근 그리드 (화면 하단 56% ~ 100%)
        if (ar3dEnabled) {
            val horizonY = h * 0.56f
            val rows = 6
            for (r in 1..rows) {
                val t = r.toFloat() / rows
                val y = horizonY + (h - horizonY) * (t * t)
                drawLine(
                    color = AccentCyan.copy(alpha = 0.14f + t * 0.28f),
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = 1.4f
                )
            }
            for (c in -4..4) {
                val topX = cx + c * (w * 0.08f)
                val botX = cx + c * (w * 0.30f)
                drawLine(
                    color = AccentCyan.copy(alpha = 0.24f),
                    start = Offset(topX, horizonY),
                    end = Offset(botX, h),
                    strokeWidth = 1.4f
                )
            }
        }

        // 2) Virtual Geofence 지정 경계 구역 (중앙 22%~78% x 25%~75%)
        if (geofenceEnabled) {
            val gx = w * 0.22f
            val gy = h * 0.25f
            val gw = w * 0.56f
            val gh = h * 0.50f
            val gfColor = if (geofenceAlert) StatusRed else StatusAmber
            drawRect(
                color = gfColor.copy(alpha = if (geofenceAlert) 0.20f else 0.08f),
                topLeft = Offset(gx, gy),
                size = Size(gw, gh)
            )
            drawRect(
                color = gfColor,
                topLeft = Offset(gx, gy),
                size = Size(gw, gh),
                style = Stroke(
                    width = if (geofenceAlert) 5f else 2.5f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(16f, 10f), 0f)
                )
            )
            if (geofenceAlert) {
                drawRect(
                    color = StatusRed.copy(alpha = 0.75f),
                    topLeft = Offset(4f, 4f),
                    size = Size(w - 8f, h - 8f),
                    style = Stroke(width = 10f)
                )
            }
        }

        // 3) 중앙 십자선
        val crossColor = Color(0x55FFFFFF)
        drawLine(crossColor, Offset(cx - 16f, cy), Offset(cx + 16f, cy), strokeWidth = 1.5f)
        drawLine(crossColor, Offset(cx, cy - 16f), Offset(cx, cy + 16f), strokeWidth = 1.5f)

        // 4) YOLOv8 실시간 탐지 후보 박스
        val candAlpha = if (telemetry.hasTarget) 0.22f else 0.55f
        telemetry.candidates.forEach { cand ->
            val b = cand.bbox
            val left = (b.cx - b.w * 0.5f) * w
            val top = (b.cy - b.h * 0.5f) * h
            drawRect(
                color = AccentCyan.copy(alpha = candAlpha),
                topLeft = Offset(left, top),
                size = Size(b.w * w, b.h * h),
                style = Stroke(width = 2f)
            )
        }

        // 5) 주 타겟(#1) 이동 궤적
        if (telemetry.primaryTrail.size >= 2) {
            val path = Path().apply {
                val first = telemetry.primaryTrail.first()
                moveTo(first.x * w, first.y * h)
                telemetry.primaryTrail.drop(1).forEach { pt -> lineTo(pt.x * w, pt.y * h) }
            }
            drawPath(
                path = path,
                color = slotColorFor(1).copy(alpha = 0.78f),
                style = Stroke(width = 3.2f, cap = StrokeCap.Round)
            )
        }

        // 6) 다중 잠금 타겟 (#1 ~ #4) 렌더링
        telemetry.targets.forEach { target ->
            val b = target.bbox
            val left = (b.cx - b.w * 0.5f) * w
            val top = (b.cy - b.h * 0.5f) * h
            val right = (b.cx + b.w * 0.5f) * w
            val bottom = (b.cy + b.h * 0.5f) * h
            val boxColor = slotColorFor(target.slotId)

            if (ar3dEnabled) {
                // AR 3D 와이어프레임 큐브 (깊이 오프셋 원근 투영)
                val dx = (cx - (left + right) * 0.5f) * 0.14f
                val dy = -((bottom - top) * 0.12f).coerceIn(10f, 36f)
                val bLeft = left + dx
                val bRight = right + dx
                val bTop = top + dy
                val bBottom = bottom + dy

                // 바닥 그림자 타원
                drawOval(
                    color = Color(0x55000000),
                    topLeft = Offset(left, bottom - 8f),
                    size = Size(right - left, 16f)
                )
                // 뒷면 사각형
                drawRect(
                    color = boxColor.copy(alpha = 0.45f),
                    topLeft = Offset(bLeft, bTop),
                    size = Size(bRight - bLeft, bBottom - bTop),
                    style = Stroke(width = 2f)
                )
                // 앞면-뒷면 연결 4개 깊이 모서리
                drawLine(boxColor.copy(alpha = 0.7f), Offset(left, top), Offset(bLeft, bTop), 2f)
                drawLine(boxColor.copy(alpha = 0.7f), Offset(right, top), Offset(bRight, bTop), 2f)
                drawLine(boxColor.copy(alpha = 0.7f), Offset(left, bottom), Offset(bLeft, bBottom), 2f)
                drawLine(boxColor.copy(alpha = 0.7f), Offset(right, bottom), Offset(bRight, bBottom), 2f)
            }

            // 앞면 모서리 브래킷
            val corner = minOf(right - left, bottom - top) * 0.24f
            drawRect(
                color = boxColor.copy(alpha = 0.24f),
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
                style = Stroke(width = 1.6f)
            )
            val sw = 5f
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
 * 갤럭시 S25+ 전용 멀티캠 HUD:
 * - 레이더·예측선 제거, 본질적 기능 집중
 * - 카메라 뷰 <-> 테슬라 리얼리티뷰 즉시 전환
 * - UW / WIDE / TELE / AUTO 렌즈 전환 + PIP + AR 3D + 구역경보 + MP4 영상 녹화
 * - 다중 타겟(#1~#4) 거리·속도 실시간 비교 바
 */
@Composable
fun TelemetryHudOverlay(
    telemetry: TelemetrySnapshot,
    autoLensSwitch: Boolean,
    classFilter: ClassFilter,
    realityViewMode: Boolean,
    pipEnabled: Boolean,
    ar3dEnabled: Boolean,
    geofenceEnabled: Boolean,
    geofenceAlertText: String?,
    isVideoRecording: Boolean,
    hasRecordedVideoToShare: Boolean,
    statusBanner: String?,
    errorMessage: String?,
    onSelectAuto: () -> Unit,
    onSelectLens: (LensRole) -> Unit,
    onSelectFilter: (ClassFilter) -> Unit,
    onToggleRealityView: () -> Unit,
    onTogglePip: () -> Unit,
    onToggleAr3d: () -> Unit,
    onToggleGeofence: () -> Unit,
    onToggleVideoRecord: () -> Unit,
    onShareLastVideo: () -> Unit,
    onClearTargets: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        // 1) 상단 바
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
                    LensBadge("UW", telemetry.uwStatus, isMain = telemetry.activeMainLens == LensRole.ULTRA_WIDE)
                    LensBadge("WIDE", telemetry.wideStatus, isMain = telemetry.activeMainLens == LensRole.WIDE)
                    LensBadge("TELE", telemetry.teleStatus, isMain = telemetry.activeMainLens == LensRole.TELE)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${telemetry.activeCamCount}/3",
                        color = if (telemetry.activeCamCount >= 3) StatusGreen else StatusAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = String.format(Locale.US, "%.0fms", telemetry.inferLatencyMs),
                        color = if (telemetry.inferLatencyMs < 35f) StatusGreen else StatusAmber,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    // 카메라 뷰 <-> 리얼리티뷰 전환 버튼
                    Text(
                        text = if (realityViewMode) "리얼리티 ON" else "리얼리티뷰",
                        color = if (realityViewMode) Color(0xFF0A101B) else Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .background(
                                if (realityViewMode) AccentCyan else Color(0xFF1E293B),
                                RoundedCornerShape(6.dp)
                            )
                            .border(1.dp, AccentCyan, RoundedCornerShape(6.dp))
                            .clickable(onClick = onToggleRealityView)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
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
                            .background(if (selected) AccentCyan else HudPanelBg, RoundedCornerShape(999.dp))
                            .border(1.dp, if (selected) AccentCyan else HudBorder, RoundedCornerShape(999.dp))
                            .clickable { onSelectFilter(filter) }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            geofenceAlertText?.let { alert ->
                Text(
                    text = alert,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(StatusRed.copy(alpha = 0.92f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 7.dp)
                )
            }

            statusBanner?.let { msg ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xCC1E3A8A), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = msg, color = Color.White, fontSize = 11.sp)
                    if (hasRecordedVideoToShare) {
                        Text(
                            text = "공유",
                            color = Color(0xFF0A101B),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .background(AccentCyan, RoundedCornerShape(6.dp))
                                .clickable(onClick = onShareLastVideo)
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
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

        // 2) 하단 다중 타겟 비교 + 시스템 상태 + 제어 바
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // 다중 타겟 (#1 ~ #4) 실시간 거리·속도 비교 바
            if (telemetry.targets.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    telemetry.targets.forEach { t ->
                        val c = slotColorFor(t.slotId)
                        Column(
                            modifier = Modifier
                                .background(HudPanelBg, RoundedCornerShape(10.dp))
                                .border(1.5.dp, c, RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp, vertical = 7.dp)
                        ) {
                            Text(
                                text = "#${t.slotId} ${CocoLabels.nameFor(t.classId)} (${t.depthSource.label})",
                                color = c,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "%.1fm · %.1fm/s · %+.0f°",
                                    t.distanceM,
                                    t.speedMps,
                                    t.azimuthDeg
                                ),
                                color = Color.White,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                    }
                }
            } else {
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
                        text = if (realityViewMode) {
                            "리얼리티뷰 활성 · 감지 객체 ${telemetry.candidates.size}개 실시간 생성 중"
                        } else {
                            "객체를 터치하면 최대 4개(#1~#4)까지 동시 잠금됩니다"
                        },
                        color = Color(0xFFE2E8F0),
                        fontSize = 11.sp
                    )
                }
            }

            // FPS / 발열 바
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(HudPanelBg, RoundedCornerShape(8.dp))
                    .border(1.dp, HudBorder, RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "UW:%.0f W:%.0f T:%.0f FPS | AI:%.0fms | 객체:%d",
                        telemetry.uwFps,
                        telemetry.wideFps,
                        telemetry.teleFps,
                        telemetry.inferLatencyMs,
                        telemetry.candidates.size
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

            // 1줄 제어: 렌즈 선택 (AUTO / UW / WIDE / TELE)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ControlChip("AUTO", selected = autoLensSwitch, onClick = onSelectAuto)
                ControlChip(
                    "UW",
                    selected = !autoLensSwitch && telemetry.activeMainLens == LensRole.ULTRA_WIDE,
                    onClick = { onSelectLens(LensRole.ULTRA_WIDE) }
                )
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
                if (telemetry.hasTarget) {
                    ControlChip("전체해제", selected = false, accent = StatusRed, onClick = onClearTargets)
                }
            }

            // 2줄 제어: 고급 기능 토글 (PIP / AR 3D / 구역경보 / MP4 녹화)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                ControlChip("PIP", selected = pipEnabled, accent = AccentCyan, onClick = onTogglePip)
                ControlChip("AR 3D", selected = ar3dEnabled, accent = StatusGreen, onClick = onToggleAr3d)
                ControlChip("구역경보", selected = geofenceEnabled, accent = StatusAmber, onClick = onToggleGeofence)
                ControlChip(
                    label = if (isVideoRecording) "● 녹화중지" else "영상녹화",
                    selected = isVideoRecording,
                    accent = StatusRed,
                    onClick = onToggleVideoRecord
                )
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
