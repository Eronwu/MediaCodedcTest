package com.kaiboer.mediacodedctest

import android.app.Activity.RESULT_OK
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ScreenEncoderService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startEncoding(intent)
            ACTION_STOP -> {
                stopEncoding()
                stopSelf()
            }
            else -> Log.w(TAG, "Unknown action: ${intent?.action}")
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopEncoding()
        super.onDestroy()
    }

    private fun startEncoding(intent: Intent) {
        if (encoder != null) {
            Log.w(TAG, "Encoder already active")
            return
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
        val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != RESULT_OK || resultData == null) {
            Log.e(TAG, "Invalid projection permission result")
            stopSelf()
            return
        }

        startForeground(NOTIFICATION_ID, createNotification())

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = try {
            projectionManager.getMediaProjection(resultCode, resultData)
        } catch (security: SecurityException) {
            Log.e(TAG, "Unable to acquire MediaProjection: ${security.message}")
            stopForegroundSafely()
            stopSelf()
            return
        }

        val width = intent.getIntExtra(EXTRA_WIDTH, 1280)
        val height = intent.getIntExtra(EXTRA_HEIGHT, 720)
        val fps = intent.getIntExtra(EXTRA_FPS, 30)
        val bitrate = intent.getIntExtra(EXTRA_BITRATE, 4_000_000)
        val density = intent.getIntExtra(EXTRA_DENSITY, resources.displayMetrics.densityDpi)
        val outputFile = createOutputFile()
        currentOutputFile = outputFile

        encoder = SurfaceEncoder(width, height, fps, bitrate, outputFile).also { surfaceEncoder ->
            val projection = mediaProjection
            if (projection == null) {
                Log.e(TAG, "MediaProjection null after acquisition")
                stopEncoding()
                return
            }
            surfaceEncoder.start(projection, density)
        }

        Log.i(TAG, "Screen encoding started: ${width}x$height@$fps bitrate=$bitrate -> ${outputFile.absolutePath}")
    }

    private fun stopEncoding() {
        val wasActive = encoder != null || mediaProjection != null
        encoder?.stop()
        encoder = null
        mediaProjection?.stop()
        mediaProjection = null
        if (wasActive) {
            stopForegroundSafely()
        }
        currentOutputFile?.let { file ->
            if (file.exists() && file.length() > 0) {
                val broadcast = Intent(ACTION_RECORDING_COMPLETED).apply {
                    putExtra(EXTRA_OUTPUT_PATH, file.absolutePath)
                }
                sendBroadcast(broadcast)
                Log.i(TAG, "Recording saved to ${file.absolutePath}")
            } else {
                Log.w(TAG, "Recording file unavailable or empty: ${file.absolutePath}")
            }
        }
        currentOutputFile = null
        Log.i(TAG, "Screen encoding stopped")
    }

    private fun createOutputFile(): File {
        val moviesDir = getExternalFilesDir(Environment.DIRECTORY_MOVIES)
            ?: File(filesDir, "recordings").also { if (!it.exists()) it.mkdirs() }
        val formatter = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        return File(moviesDir, "capture_${formatter.format(Date())}.mp4")
    }

    private fun stopForegroundSafely() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Screen Encoder",
                NotificationManager.IMPORTANCE_LOW
            )

            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("屏幕编码进行中")
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "ScreenEncoderService"
        private const val CHANNEL_ID = "screen_encoder_channel"
        private const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.kaiboer.mediacodedctest.action.START"
        const val ACTION_STOP = "com.kaiboer.mediacodedctest.action.STOP"
        const val ACTION_RECORDING_COMPLETED = "com.kaiboer.mediacodedctest.action.RECORDING_COMPLETED"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_FPS = "fps"
        const val EXTRA_BITRATE = "bitrate"
        const val EXTRA_DENSITY = "density"
        const val EXTRA_OUTPUT_PATH = "output_path"

        fun createStartIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            width: Int,
            height: Int,
            fps: Int,
            bitrate: Int,
            density: Int
        ): Intent = Intent(context, ScreenEncoderService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_WIDTH, width)
            putExtra(EXTRA_HEIGHT, height)
            putExtra(EXTRA_FPS, fps)
            putExtra(EXTRA_BITRATE, bitrate)
            putExtra(EXTRA_DENSITY, density)
        }

        fun createStopIntent(context: Context): Intent = Intent(context, ScreenEncoderService::class.java).apply {
            action = ACTION_STOP
        }
    }

    private var encoder: SurfaceEncoder? = null
    private var mediaProjection: android.media.projection.MediaProjection? = null
    private var currentOutputFile: File? = null
}
