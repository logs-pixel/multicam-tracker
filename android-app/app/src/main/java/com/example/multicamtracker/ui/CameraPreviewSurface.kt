package com.example.multicamtracker.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.viewinterop.AndroidView
import com.example.multicamtracker.camera.LogicalCameraManager

/**
 * 4:3 네이티브 센서 버퍼(1440x1080)를 세로 3:4 컨테이너에 왜곡 없이 1:1 매핑하는 TextureView.
 */
@Composable
fun CameraPreviewSurface(
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onTapNormalized: (Float, Float) -> Unit,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val w = size.width.coerceAtLeast(1).toFloat()
                    val h = size.height.coerceAtLeast(1).toFloat()
                    onTapNormalized(
                        (offset.x / w).coerceIn(0f, 1f),
                        (offset.y / h).coerceIn(0f, 1f)
                    )
                }
            },
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var activeSurface: Surface? = null

                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        st.setDefaultBufferSize(
                            LogicalCameraManager.PREVIEW_WIDTH,
                            LogicalCameraManager.PREVIEW_HEIGHT
                        )
                        val s = Surface(st)
                        activeSurface = s
                        onSurfaceReady(s)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        onSurfaceDestroyed()
                        activeSurface?.release()
                        activeSurface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        }
    )
}

/**
 * PIP(화면 속 화면) 보조 물리 렌즈 실시간 프리뷰 TextureView.
 * 터치하면 메인 렌즈와 PIP 렌즈를 즉시 맞교환합니다.
 */
@Composable
fun PipPreviewSurface(
    onSurfaceReady: (Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onSwapClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    AndroidView(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures { onSwapClick() }
            },
        factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var activeSurface: Surface? = null

                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        st.setDefaultBufferSize(
                            LogicalCameraManager.PIP_WIDTH,
                            LogicalCameraManager.PIP_HEIGHT
                        )
                        val s = Surface(st)
                        activeSurface = s
                        onSurfaceReady(s)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        onSurfaceDestroyed()
                        activeSurface?.release()
                        activeSurface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        }
    )
}
