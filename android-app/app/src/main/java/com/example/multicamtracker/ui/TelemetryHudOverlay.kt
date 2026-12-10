package com.example.multicamtracker.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.multicamtracker.camera.LensRole
import com.example.multicamtracker.jni.ClassFilter
import com.example.multicamtracker.jni.CocoLabels
import com.example.multicamtracker.jni.TelemetrySnapshot
import java.util.Locale

private val GlassDark = Color(0xCC111827)
private val GlassSoft = Color(0x991F2937)
private val GlassStroke = Color(0x33FFFFFF)
private val TossBlue = Color(0xFF3182F6)
private val AppleYellow = Color(0xFFFFD60A)
private val AlertRed = Color(0xFFFF453A)
private val OkGreen = Color(0xFF30D158)
private val MutedText = Color(0xFFB0B8C1)

/**
 * 3:4 카메라 뷰파인더 위 1:1 추적 오버레이.
 * 애플 카메라 AF 브래킷 느낌의 정제된 타겟 박스 + 지정 구역 경보 표시.
 */
@Composable
fun TrackingCanvasOverlay(
    telemetry: TelemetrySnapshot,
    geofenceEnabled: Boolean,
    geofenceAlert: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height

        // 지정 구역 경보(Virtual Geofence)
        if (geofenceEnabled) {
            val gx = w * 0.22f
            val gy = h * 0.25f
            val gw = w * 0.56f
            val gh = h * 0.50f
            val gfColor = if (geofenceAlert) AlertRed else AppleYellow
            drawRoundRect(
                color = gfColor.copy(alpha = if (geofenceAlert) 0.18f else 0.06f),
                topLeft = Offset(gx, gy),
                size = Size(gw, gh),
                cornerRadius = CornerRadius(24f, 24f)
            )
            drawRoundRect(
                color = gfColor,
                topLeft = Offset(gx, gy),
                size = Size(gw, gh),
                cornerRadius = CornerRadius(24f, 24f),
                style = Stroke(
                    width = if (geofenceAlert) 5f else 2.4f,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(18f, 12f), 0f)
                )
            )
            if (geofenceAlert) {
                drawRect(
                    color = AlertRed.copy(alpha = 0.8f),
                    topLeft = Offset(4f, 4f),
                    size = Size(w - 8f, h - 8f),
                    style = Stroke(width = 10f)
                )
            }
        }

        // 감지 후보 박스 (타겟 미지정 시 은은한 흰색 테두리)
        val candAlpha = if (telemetry.hasTarget) 0.16f else 0.42f
        telemetry.candidates.forEach { cand ->
            val b = cand.bbox
            val left = (b.cx - b.w * 0.5f) * w
            val top = (b.cy - b.h * 0.5f) * h
            drawRoundRect(
                color = Color.White.copy(alpha = candAlpha),
                topLeft = Offset(left, top),
                size = Size(b.w * w, b.h * h),
                cornerRadius = CornerRadius(14f, 14f),
                style = Stroke(width = 2f)
            )
        }

        // 주 타겟(#1) 부드러운 이동 궤적
        if (telemetry.primaryTrail.size >= 2) {
            val path = Path().apply {
                val first = telemetry.primaryTrail.first()
                moveTo(first.x * w, first.y * h)
                telemetry.primaryTrail.drop(1).forEach { pt -> lineTo(pt.x * w, pt.y * h) }
            }
            drawPath(
                path = path,
                color = slotColorFor(1).copy(alpha = 0.72f),
                style = Stroke(width = 3.5f, cap = StrokeCap.Round)
            )
        }

        // 다중 잠금 타겟 (#1 ~ #4) - 애플 스타일 굵은 코너 브래킷
        telemetry.targets.forEach { target ->
            val b = target.bbox
            val left = (b.cx - b.w * 0.5f) * w
            val top = (b.cy - b.h * 0.5f) * h
            val right = (b.cx + b.w * 0.5f) * w
            val bottom = (b.cy + b.h * 0.5f) * h
            val corner = minOf(right - left, bottom - top) * 0.24f
            val c = slotColorFor(target.slotId)

            drawRoundRect(
                color = c.copy(alpha = 0.14f),
                topLeft = Offset(left, top),
                size = Size(right - left, bottom - top),
                cornerRadius = CornerRadius(16f, 16f)
            )
            val sw = 5.5f
            drawLine(c, Offset(left, top), Offset(left + corner, top), sw, StrokeCap.Round)
            drawLine(c, Offset(left, top), Offset(left, top + corner), sw, StrokeCap.Round)
            drawLine(c, Offset(right, top), Offset(right - corner, top), sw, StrokeCap.Round)
            drawLine(c, Offset(right, top), Offset(right, top + corner), sw, StrokeCap.Round)
            drawLine(c, Offset(left, bottom), Offset(left + corner, bottom), sw, StrokeCap.Round)
            drawLine(c, Offset(left, bottom), Offset(left, bottom - corner), sw, StrokeCap.Round)
            drawLine(c, Offset(right, bottom), Offset(right - corner, bottom), sw, StrokeCap.Round)
            drawLine(c, Offset(right, bottom), Offset(right, bottom - corner), sw, StrokeCap.Round)
        }
    }
}

/**
 * 토스(Toss) & 애플(Apple) 스타일 극미니멀 HUD.
 * - 상단 다이나믹 필: 응답속도(ms) + 활성 렌즈 수 + [카메라 | 리얼리티] 세그먼트
 * - 하단 독: 다중 타겟 카드 + [0.6x · 1x · 3x · 자동] 배율 휠 + 4개 본질 액션(PIP · 구역경보 · MP4 녹화 · 필터)
 */
@Composable
fun TelemetryHudOverlay(
    telemetry: TelemetrySnapshot,
    autoLensSwitch: Boolean,
    classFilter: ClassFilter,
    realityViewMode: Boolean,
    pipEnabled: Boolean,
    geofenceEnabled: Boolean,
    geofenceAlertText: String?,
    isVideoRecording: Boolean,
    hasRecordedVideoToShare: Boolean,
    statusBanner: String?,
    errorMessage: String?,
    onSelectAuto: () -> Unit,
    onSelectLens: (LensRole) -> Unit,
    onCycleFilter: () -> Unit,
    onSetRealityView: (Boolean) -> Unit,
    onTogglePip: () -> Unit,
    onToggleGeofence: () -> Unit,
    onToggleVideoRecord: () -> Unit,
    onShareLastVideo: () -> Unit,
    onClearTargets: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier.fillMaxSize()) {
        // 1) 상단 다이나믹 필 (Apple Dynamic Island 느낌)
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(999.dp))
                    .background(GlassDark)
                    .border(1.dp, GlassStroke, RoundedCornerShape(999.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 좌측: AI 응답속도 도트 + 활성 렌즈 수
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val fast = telemetry.inferLatencyMs in 0.1f..99.9f
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (fast) OkGreen else AppleYellow)
                    )
                    Text(
                        text = if (telemetry.inferLatencyMs > 0.1f) {
                            String.format(Locale.US, "%.0fms", telemetry.inferLatencyMs)
                        } else "준비중",
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "· ${telemetry.activeCamCount}렌즈",
                        color = MutedText,
                        fontSize = 12.sp
                    )
                }

                // 우측: 애플 세그먼트 컨트롤 [카메라 | 리얼리티]
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(GlassSoft)
                        .padding(3.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    SegmentPill(
                        label = "카메라",
                        selected = !realityViewMode,
                        onClick = { onSetRealityView(false) }
                    )
                    SegmentPill(
                        label = "리얼리티",
                        selected = realityViewMode,
                        onClick = { onSetRealityView(true) }
                    )
                }
            }

            // 구역 침입/이탈 경보 토스트
            geofenceAlertText?.let { alert ->
                Text(
                    text = alert,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(AlertRed.copy(alpha = 0.94f))
                        .padding(horizontal = 16.dp, vertical = 9.dp)
                )
            }

            // 녹화 상태/공유 토스 스타일 토스트
            statusBanner?.let { msg ->
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .background(GlassDark)
                        .border(1.dp, GlassStroke, RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(text = msg, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    if (hasRecordedVideoToShare) {
                        Text(
                            text = "공유",
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(TossBlue)
                                .clickable(onClick = onShareLastVideo)
                                .padding(horizontal = 10.dp, vertical = 4.dp)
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
                        .clip(RoundedCornerShape(12.dp))
                        .background(AlertRed.copy(alpha = 0.9f))
                        .padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }

        // 2) 하단 컨트롤 독 (Apple Camera + Toss Card)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 다중 타겟 (#1 ~ #4) 토스 스타일 비교 카드
            if (telemetry.targets.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    telemetry.targets.forEach { t ->
                        val c = slotColorFor(t.slotId)
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(GlassDark)
                                .border(1.5.dp, c.copy(alpha = 0.85f), RoundedCornerShape(16.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(22.dp)
                                    .clip(CircleShape)
                                    .background(c),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${t.slotId}",
                                    color = Color(0xFF0A0F1A),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold
                                )
                            }
                            Column {
                                Text(
                                    text = CocoLabels.nameFor(t.classId),
                                    color = MutedText,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = String.format(Locale.US, "%.1fm · %.1fm/s", t.distanceM, t.speedMps),
                                    color = Color.White,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    // 전체 해제 원형 버튼
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .background(GlassDark)
                            .border(1.dp, GlassStroke, RoundedCornerShape(16.dp))
                            .clickable(onClick = onClearTargets)
                            .padding(horizontal = 12.dp, vertical = 12.dp)
                    ) {
                        Text(text = "해제", color = AlertRed, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // 애플 카메라 스타일 배율 휠 알약: [0.6x · 1x · 3x · 자동]
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(GlassDark)
                    .border(1.dp, GlassStroke, RoundedCornerShape(999.dp))
                    .padding(horizontal = 6.dp, vertical = 5.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ZoomPill(
                    label = "0.6x",
                    selected = !autoLensSwitch && telemetry.activeMainLens == LensRole.ULTRA_WIDE,
                    onClick = { onSelectLens(LensRole.ULTRA_WIDE) }
                )
                ZoomPill(
                    label = "1x",
                    selected = !autoLensSwitch && telemetry.activeMainLens == LensRole.WIDE,
                    onClick = { onSelectLens(LensRole.WIDE) }
                )
                ZoomPill(
                    label = "3x",
                    selected = !autoLensSwitch && telemetry.activeMainLens == LensRole.TELE,
                    onClick = { onSelectLens(LensRole.TELE) }
                )
                ZoomPill(
                    label = "자동",
                    selected = autoLensSwitch,
                    onClick = onSelectAuto
                )
            }

            // 하단 본질 액션 바: [PIP] [구역경보]  (● MP4 녹화)  [필터]
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                ActionPill(
                    label = "PIP",
                    active = pipEnabled && !realityViewMode,
                    activeColor = TossBlue,
                    onClick = onTogglePip
                )
                ActionPill(
                    label = "구역경보",
                    active = geofenceEnabled,
                    activeColor = AppleYellow,
                    onClick = onToggleGeofence
                )

                // 애플 카메라 스타일 원형 녹화 셔터 버튼
                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .border(3.dp, Color.White, CircleShape)
                        .clickable(onClick = onToggleVideoRecord),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(if (isVideoRecording) 24.dp else 48.dp)
                            .clip(if (isVideoRecording) RoundedCornerShape(6.dp) else CircleShape)
                            .background(AlertRed)
                    )
                }

                ActionPill(
                    label = classFilter.label,
                    active = classFilter != ClassFilter.ALL,
                    activeColor = TossBlue,
                    onClick = onCycleFilter
                )
            }
        }
    }
}

@Composable
private fun SegmentPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (selected) Color.White else MutedText,
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) TossBlue else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp)
    )
}

@Composable
private fun ZoomPill(label: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        color = if (selected) AppleYellow else Color.White,
        fontSize = 12.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) Color(0x33FFFFFF) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    )
}

@Composable
private fun ActionPill(
    label: String,
    active: Boolean,
    activeColor: Color,
    onClick: () -> Unit
) {
    Text(
        text = label,
        color = if (active) Color(0xFF0A0F1A) else Color.White,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (active) activeColor else GlassDark)
            .border(1.dp, if (active) activeColor else GlassStroke, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    )
}
