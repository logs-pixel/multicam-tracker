package com.example.multicamtracker

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.multicamtracker.ui.CameraPreviewSurface
import com.example.multicamtracker.ui.TelemetryHudOverlay
import com.example.multicamtracker.ui.TrackerViewModel
import com.example.multicamtracker.ui.TrackingCanvasOverlay

class MainActivity : ComponentActivity() {
    private val viewModel: TrackerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val context = LocalContext.current
            var hasPermission by remember {
                mutableStateOf(
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
            }

            val launcher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                hasPermission = granted
            }

            LaunchedEffect(Unit) {
                if (!hasPermission) {
                    launcher.launch(Manifest.permission.CAMERA)
                }
            }

            if (hasPermission) {
                val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
                val autoLens by viewModel.autoLensSwitch.collectAsStateWithLifecycle()
                val classFilter by viewModel.classFilter.collectAsStateWithLifecycle()
                val showRadar by viewModel.showRadar.collectAsStateWithLifecycle()
                val showLead by viewModel.showLeadPoint.collectAsStateWithLifecycle()
                val isRecording by viewModel.isRecording.collectAsStateWithLifecycle()
                val recordedSamples by viewModel.recordedSamples.collectAsStateWithLifecycle()
                val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()
                val errorMsg by viewModel.errorMessage.collectAsStateWithLifecycle()

                Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                    // 4:3 네이티브 센서 버퍼를 세로 3:4 비율 컨테이너에 왜곡 없이 1:1 매핑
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
                        TrackingCanvasOverlay(
                            telemetry = telemetry,
                            showLeadPoint = showLead
                        )
                    }

                    // 전체 화면 상/하단 HUD 및 우측 레이더 미니맵
                    TelemetryHudOverlay(
                        telemetry = telemetry,
                        autoLensSwitch = autoLens,
                        classFilter = classFilter,
                        showRadar = showRadar,
                        showLeadPoint = showLead,
                        isRecording = isRecording,
                        recordedSamples = recordedSamples,
                        statusBanner = statusBanner,
                        errorMessage = errorMsg,
                        onSelectAuto = { viewModel.setLensControl(auto = true) },
                        onSelectLens = { role -> viewModel.setLensControl(auto = false, manualRole = role) },
                        onSelectFilter = viewModel::setClassFilter,
                        onToggleRadar = viewModel::toggleRadar,
                        onToggleLead = viewModel::toggleLeadPoint,
                        onToggleRecording = viewModel::toggleRecording,
                        onClearTarget = viewModel::clearTarget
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
                        text = "3중 카메라 추적을 위해 카메라 권한이 필요합니다.",
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) {
                        Text("카메라 권한 허용")
                    }
                }
            }
        }
    }
}
