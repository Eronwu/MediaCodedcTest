package com.kaiboer.mediacodedctest

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.kaiboer.mediacodedctest.ui.theme.MediaCodedcTestTheme
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MediaCodedcTestTheme {
                EncoderScreen(
                    onStart = { requestProjection() },
                    onStop = { stopEncoding() }
                )
            }
        }
    }

    private var pendingStart: (() -> Unit)? = null

    private fun requestProjection() {
        pendingStart?.invoke()
    }

    private fun stopEncoding() {
        startService(ScreenEncoderService.createStopIntent(this))
    }

    @Composable
    private fun EncoderScreen(onStart: () -> Unit, onStop: () -> Unit) {
        var isEncoding by remember { mutableStateOf(false) }
        var lastVideoPath by remember { mutableStateOf<String?>(null) }
        var videoViewRef by remember { mutableStateOf<VideoView?>(null) }
        val metrics = resources.displayMetrics
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == RESULT_OK && result.data != null) {
                val intent = ScreenEncoderService.createStartIntent(
                    context = this,
                    resultCode = result.resultCode,
                    resultData = result.data!!,
                    width = metrics.widthPixels,
                    height = metrics.heightPixels,
                    fps = 30,
                    bitrate = 4_000_000,
                    density = metrics.densityDpi
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                isEncoding = true
                lastVideoPath = null
                videoViewRef?.stopPlayback()
                videoViewRef = null
            }
        }

        DisposableEffect(Unit) {
            val filter = IntentFilter(ScreenEncoderService.ACTION_RECORDING_COMPLETED)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val path = intent?.getStringExtra(ScreenEncoderService.EXTRA_OUTPUT_PATH)
                    if (!path.isNullOrEmpty()) {
                        isEncoding = false
                        lastVideoPath = path
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            }

            pendingStart = {
                val projectionManager = getSystemService(MediaProjectionManager::class.java)
                launcher.launch(projectionManager.createScreenCaptureIntent())
            }

            onDispose {
                try {
                    unregisterReceiver(receiver)
                } catch (_: IllegalArgumentException) {
                    // receiver already unregistered
                }
                pendingStart = null
            }
        }

        Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = if (isEncoding) "编码进行中..." else "点击开始进行投屏编码测试",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(24.dp))
                Button(onClick = {
                    if (!isEncoding) {
                        onStart()
                    }
                }, enabled = !isEncoding) {
                    Text("开始采集")
                }
                Spacer(modifier = Modifier.height(12.dp))
                Button(onClick = {
                    if (isEncoding) {
                        onStop()
                        isEncoding = false
                    }
                }, enabled = isEncoding) {
                    Text("停止采集")
                }

                lastVideoPath?.let { path ->
                    Spacer(modifier = Modifier.height(24.dp))
                    Text(
                        text = "最近录制文件:\n$path",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    AndroidView(
                        factory = { context ->
                            VideoView(context).apply {
                                val controller = MediaController(context)
                                controller.setAnchorView(this)
                                setMediaController(controller)
                                setOnPreparedListener { seekTo(1) }
                                setVideoURI(Uri.fromFile(File(path)))
                                tag = path
                                videoViewRef = this
                            }
                        },
                        update = { view ->
                            if (view.tag != path) {
                                view.setVideoURI(Uri.fromFile(File(path)))
                                view.seekTo(1)
                                view.tag = path
                            }
                            videoViewRef = view
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(onClick = {
                        try {
                            videoViewRef?.start()
                        } catch (_: Throwable) {
                            // ignore demo playback errors
                        }
                    }) {
                        Text("播放录制视频")
                    }
                }
            }
        }
    }
}
