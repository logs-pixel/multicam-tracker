package com.example.multicamtracker.recording

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android 15 (갤럭시 S25+) 호환 HUD 통합 MP4 화면 녹화 서비스.
 * 카메라 + PIP + AR 3D + 리얼리티뷰 + 모든 HUD 오버레이를 그대로 Movies/MultiCamTracker 폴더의 MP4로 저장합니다.
 */
class ScreenRecorderService : Service() {
    companion object {
        private const val TAG = "ScreenRecorderSvc"
        private const val CHANNEL_ID = "multicam_rec_channel"
        private const val NOTIF_ID = 4001
        const val ACTION_START = "com.example.multicamtracker.REC_START"
        const val ACTION_STOP = "com.example.multicamtracker.REC_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_DPI = "dpi"

        @Volatile
        var onRecordingFinished: ((Uri?, String?) -> Unit)? = null
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaRecorder: MediaRecorder? = null
    private var currentUri: Uri? = null
    private var currentPfd: ParcelFileDescriptor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startForegroundNotification()
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                val width = intent.getIntExtra(EXTRA_WIDTH, 1080)
                val height = intent.getIntExtra(EXTRA_HEIGHT, 2340)
                val dpi = intent.getIntExtra(EXTRA_DPI, 420)
                if (data != null) {
                    beginRecording(code, data, width, height, dpi)
                } else {
                    stopSelf()
                }
            }
            ACTION_STOP -> {
                finishRecording(null)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "MultiCam 영상 녹화",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(ch)
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("MultiCam Tracker 녹화 중")
            .setContentText("HUD 오버레이가 포함된 영상을 MP4로 저장하고 있어요.")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun beginRecording(resultCode: Int, data: Intent, rawW: Int, rawH: Int, dpi: Int) {
        try {
            // 인코더 호환성을 위해 짝수 해상도(최대 1080p 비율 유지)로 정규화
            val scale = if (rawW > 1080) 1080f / rawW else 1f
            val recW = ((rawW * scale).toInt() / 16) * 16
            val recH = ((rawH * scale).toInt() / 16) * 16

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "MultiCam_$stamp.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/MultiCamTracker")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore 파일 생성 실패")
            currentUri = uri
            val pfd = contentResolver.openFileDescriptor(uri, "rw")
                ?: throw IllegalStateException("파일 디스크립터 열기 실패")
            currentPfd = pfd

            val recorder = MediaRecorder(this).apply {
                setVideoSource(MediaRecorder.VideoSource.SURFACE)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setOutputFile(pfd.fileDescriptor)
                setVideoSize(recW, recH)
                setVideoEncoder(MediaRecorder.VideoEncoder.H264)
                setVideoEncodingBitRate(10_000_000)
                setVideoFrameRate(30)
                prepare()
            }
            mediaRecorder = recorder

            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, data)
            mediaProjection = proj

            // Android 15 필수: createVirtualDisplay 전 콜백 등록
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    finishRecording(null)
                    stopSelf()
                }
            }, Handler(Looper.getMainLooper()))

            virtualDisplay = proj.createVirtualDisplay(
                "MultiCamHUDRec",
                recW,
                recH,
                dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                recorder.surface,
                null,
                null
            )
            recorder.start()
            Log.i(TAG, "MP4 녹화 시작: ${recW}x${recH}")
        } catch (e: Throwable) {
            Log.e(TAG, "녹화 시작 오류: ${e.message}", e)
            finishRecording("녹화 시작 실패: ${e.message}")
            stopSelf()
        }
    }

    private fun finishRecording(error: String?) {
        runCatching { mediaRecorder?.stop() }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null

        runCatching { virtualDisplay?.release() }
        virtualDisplay = null

        runCatching { mediaProjection?.stop() }
        mediaProjection = null

        runCatching { currentPfd?.close() }
        currentPfd = null

        val savedUri = currentUri
        currentUri = null

        if (savedUri != null && error == null) {
            runCatching {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                contentResolver.update(savedUri, done, null, null)
            }
            onRecordingFinished?.invoke(savedUri, null)
        } else {
            if (savedUri != null) {
                runCatching { contentResolver.delete(savedUri, null, null) }
            }
            onRecordingFinished?.invoke(null, error)
        }
    }

    override fun onDestroy() {
        finishRecording(null)
        super.onDestroy()
    }
}
