package com.example.multicamtracker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.multicamtracker.recording.ScreenRecorderService
import com.example.multicamtracker.ui.CameraPreviewSurface
import com.example.multicamtracker.ui.PipPreviewSurface
import com.example.multicamtracker.ui.RealityViewCanvas
import com.example.multicamtracker.ui.TelemetryHudOverlay
import com.example.multicamtracker.ui.TrackerViewModel
import com.example.multicamtracker.ui.TrackingCanvasOverlay

class MainActivity : ComponentActivity() {
    private val viewModel: TrackerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ScreenRecorderService.onRecordingFinished = { uri, err ->
            runOnUiThread {
                viewModel.setVideoRecordingState(recording = false, savedUri = uri, error = err)
            }
        }

        setContent {
            val context = LocalContext.current
            var hasPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }

            val permLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestMultiplePermissions()
            ) { map ->
                hasPermission = map[Manifest.permission.CAMERA] == true ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            }

            val screenCapLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { result ->
                if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                    val dm = resources.displayMetrics
                    val svcIntent = Intent(this, ScreenRecorderService::class.java).apply {
                        action = ScreenRecorderService.ACTION_START
                        putExtra(ScreenRecorderService.EXTRA_RESULT_CODE, result.resultCode)
                        putExtra(ScreenRecorderService.EXTRA_RESULT_DATA, result.data)
                        putExtra(ScreenRecorderService.EXTRA_WIDTH, dm.widthPixels)
                        putExtra(ScreenRecorderService.EXTRA_HEIGHT, dm.heightPixels)
                        putExtra(ScreenRecorderService.EXTRA_DPI, dm.densityDpi)
                    }
                    ContextCompat.startForegroundService(this, svcIntent)
                    viewModel.setVideoRecordingState(recording = true)
                }
            }

            LaunchedEffect(Unit) {
                if (!hasPermission) {
                    permLauncher.launch(
                        arrayOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)
                    )
                }
            }

            if (hasPermission) {
                val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
                val autoLens by viewModel.autoLensSwitch.collectAsStateWithLifecycle()
                val classFilter by viewModel.classFilter.collectAsStateWithLifecycle()
                val realityViewMode by viewModel.realityViewMode.collectAsStateWithLifecycle()
                val pipEnabled by viewModel.pipEnabled.collectAsStateWithLifecycle()
                val pipLensRole by viewModel.pipLensRole.collectAsStateWithLifecycle()
                val ar3dEnabled by viewModel.ar3dEnabled.collectAsStateWithLifecycle()
                val geofenceEnabled by viewModel.geofenceEnabled.collectAsStateWithLifecycle()
                val geofenceAlertText by viewModel.geofenceAlertText.collectAsStateWithLifecycle()
                val pitchRad by viewModel.pitchRad.collectAsStateWithLifecycle()
                val isVideoRecording by viewModel.isVideoRecording.collectAsStateWithLifecycle()
                val lastVideoUri by viewModel.lastRecordedVideoUri.collectAsStateWithLifecycle()
                val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()
                val errorMsg by viewModel.errorMessage.collectAsStateWithLifecycle()

                Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                    // 1) 카메라 3:4 프리뷰 + 추적 오버레이 (리얼리티뷰 중에도 백그라운드에서 카메라 세션 유지)
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxWidth()
                            .aspectRatio(3f / 4f)
                    ) {
                        CameraPreviewSurface(
                            onSurfaceReady = viewModel::onPreviewSurfaceReady,
                            onSurfaceDestroyed = viewModel::onPreviewSurfaceDestroyed,
                            onTapNormalized = viewModel::onPreviewTapped
                        )
                        if (!realityViewMode) {
                            TrackingCanvasOverlay(
                                telemetry = telemetry,
                                ar3dEnabled = ar3dEnabled,
                                geofenceEnabled = geofenceEnabled,
                                geofenceAlert = geofenceAlertText != null
                            )
                        }
                    }

                    // 2) 테슬라 스타일 실시간 3D 리얼리티뷰 모드
                    if (realityViewMode) {
                        RealityViewCanvas(
                            telemetry = telemetry,
                            geofenceEnabled = geofenceEnabled,
                            geofenceAlert = geofenceAlertText != null,
                            pitchRad = pitchRad
                        )
                    }

                    // 3) PIP 보조 물리 렌즈 실시간 미니 프리뷰 (우측 상단, 탭하면 메인↔PIP 스왑)
                    if (pipEnabled && !realityViewMode) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .statusBarsPadding()
                                .padding(top = 92.dp, end = 12.dp)
                                .size(width = 96.dp, height = 128.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .border(1.5.dp, Color(0xFF38BDF8), RoundedCornerShape(10.dp))
                                .background(Color.Black)
                        ) {
                            PipPreviewSurface(
                                onSurfaceReady = viewModel::onPipSurfaceReady,
                                onSurfaceDestroyed = viewModel::onPipSurfaceDestroyed,
                                onSwapClick = viewModel::swapMainAndPip
                            )
                            Text(
                                text = "PIP · ${pipLensRole.label}",
                                color = Color.White,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .background(Color(0xAA0A101B))
                                    .padding(horizontal = 5.dp, vertical = 2.dp)
                            )
                        }
                    }

                    // 4) 전체 화면 상/하단 HUD
                    TelemetryHudOverlay(
                        telemetry = telemetry,
                        autoLensSwitch = autoLens,
                        classFilter = classFilter,
                        realityViewMode = realityViewMode,
                        pipEnabled = pipEnabled,
                        ar3dEnabled = ar3dEnabled,
                        geofenceEnabled = geofenceEnabled,
                        geofenceAlertText = geofenceAlertText,
                        isVideoRecording = isVideoRecording,
                        hasRecordedVideoToShare = lastVideoUri != null,
                        statusBanner = statusBanner,
                        errorMessage = errorMsg,
                        onSelectAuto = { viewModel.setLensControl(auto = true) },
                        onSelectLens = { role -> viewModel.setLensControl(auto = false, manualRole = role) },
                        onSelectFilter = viewModel::setClassFilter,
                        onToggleRealityView = viewModel::toggleRealityView,
                        onTogglePip = viewModel::togglePip,
                        onToggleAr3d = viewModel::toggleAr3d,
                        onToggleGeofence = viewModel::toggleGeofence,
                        onToggleVideoRecord = {
                            if (isVideoRecording) {
                                val stopIntent = Intent(this@MainActivity, ScreenRecorderService::class.java).apply {
                                    action = ScreenRecorderService.ACTION_STOP
                                }
                                startService(stopIntent)
                            } else {
                                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                screenCapLauncher.launch(mpm.createScreenCaptureIntent())
                            }
                        },
                        onShareLastVideo = {
                            lastVideoUri?.let { uri ->
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "video/mp4"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                startActivity(Intent.createChooser(share, "추적 영상 공유"))
                            }
                        },
                        onClearTargets = viewModel::clearTargets
                    )
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0F172A))
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "갤럭시 S25+ 3중 카메라 추적을 위해 카메라 권한이 필요합니다.",
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(onClick = {
                        permLauncher.launch(
                            arrayOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)
                        )
                    }) {
                        Text("카메라 권한 허용")
                    }
                }
            }
        }
    }
}
