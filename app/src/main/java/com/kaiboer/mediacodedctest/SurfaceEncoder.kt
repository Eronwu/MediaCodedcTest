package com.kaiboer.mediacodedctest

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.projection.MediaProjection
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SurfaceEncoder"

class SurfaceEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val outputFile: File
) {

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private val running = AtomicBoolean(false)
    private var mediaMuxer: MediaMuxer? = null
    private var muxerTrackIndex: Int = -1
    private var muxerStarted = false

    @Synchronized
    fun start(projection: MediaProjection, densityDpi: Int) {
        if (running.get()) {
            Log.w(TAG, "start ignored, encoder already running")
            return
        }

        val alignedWidth = alignTo16(width)
        val alignedHeight = alignTo16(height)
        Log.i(
            TAG,
            "Preparing encoder: requested=${width}x$height aligned=${alignedWidth}x$alignedHeight fps=$fps bitrate=$bitrate"
        )

        outputFile.parentFile?.let { parent ->
            if (!parent.exists() && !parent.mkdirs()) {
                Log.w(TAG, "Failed to create parent directory: ${parent.absolutePath}")
            }
        }

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, alignedWidth, alignedHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }

        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = createInputSurface()
            start()
        }

        val surface = inputSurface ?: error("Encoder surface unavailable")
        virtualDisplay = projection.createVirtualDisplay(
            "SurfaceEncoderDisplay",
            alignedWidth,
            alignedHeight,
            densityDpi,
            0,
            surface,
            null,
            null
        )

        running.set(true)
        drainCodec()
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) {
            return
        }
        virtualDisplay?.release()
        virtualDisplay = null

        codec?.let { encoder ->
            try {
                encoder.signalEndOfInputStream()
            } catch (t: Throwable) {
                Log.w(TAG, "signalEndOfInputStream failed: ${t.message}")
            }
            try {
                encoder.stop()
            } catch (t: Throwable) {
                Log.w(TAG, "stop failed: ${t.message}")
            }
            encoder.release()
        }
        codec = null
        inputSurface = null
        releaseMuxer()
        Log.i(TAG, "Encoder stopped")
    }

    private fun alignTo16(value: Int): Int = (value + 15) and 15.inv()

    private fun drainCodec() {
        val encoder = codec ?: return
        Thread {
            Log.i(TAG, "Drain thread started")
            val bufferInfo = MediaCodec.BufferInfo()
            while (running.get()) {
                val outputIndex = try {
                    encoder.dequeueOutputBuffer(bufferInfo, 5_000)
                } catch (t: Throwable) {
                    if (running.get()) {
                        Log.e(TAG, "dequeueOutputBuffer failed: ${t.message}")
                    }
                    break
                }
                if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    continue
                }
                when (outputIndex) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFormat = encoder.outputFormat
                        Log.i(TAG, "Output format changed: $newFormat")
                        onOutputFormatChanged(newFormat)
                    }
                    MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                        // Deprecated but keep for completeness
                        Log.i(TAG, "Output buffers changed")
                    }
                    else -> {
                        if (outputIndex >= 0) {
                            val encodedData: ByteBuffer? = try {
                                encoder.getOutputBuffer(outputIndex)
                            } catch (t: Throwable) {
                                Log.e(TAG, "getOutputBuffer failed: ${t.message}")
                                null
                            }
                            if (encodedData != null) {
                                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                    bufferInfo.size = 0
                                }
                                val isKeyFrame = bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                Log.i(
                                    TAG,
                                    "Encoded frame: size=${bufferInfo.size} ts=${bufferInfo.presentationTimeUs} keyFrame=$isKeyFrame"
                                )
                                if (bufferInfo.size > 0) {
                                    writeSampleData(encodedData, bufferInfo)
                                }
                            }
                            encoder.releaseOutputBuffer(outputIndex, false)
                            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                Log.i(TAG, "End of stream signaled")
                                break
                            }
                        }
                    }
                }
            }
            Log.i(TAG, "Drain thread finished")
        }.apply { isDaemon = true }.start()
    }

    private fun onOutputFormatChanged(format: MediaFormat) {
        if (muxerStarted) return
        try {
            mediaMuxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                muxerTrackIndex = addTrack(format)
                start()
            }
            muxerStarted = true
            Log.i(TAG, "MediaMuxer started at ${outputFile.absolutePath}")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start MediaMuxer: ${t.message}")
        }
    }

    private fun writeSampleData(encodedData: ByteBuffer, bufferInfo: MediaCodec.BufferInfo) {
        if (!muxerStarted || muxerTrackIndex < 0) return
        try {
            encodedData.position(bufferInfo.offset)
            encodedData.limit(bufferInfo.offset + bufferInfo.size)
            mediaMuxer?.writeSampleData(muxerTrackIndex, encodedData, bufferInfo)
        } catch (t: Throwable) {
            Log.e(TAG, "writeSampleData failed: ${t.message}")
        }
    }

    private fun releaseMuxer() {
        if (!muxerStarted) {
            mediaMuxer?.release()
            mediaMuxer = null
            muxerTrackIndex = -1
            return
        }
        try {
            mediaMuxer?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "MediaMuxer stop failed: ${t.message}")
        } finally {
            mediaMuxer?.release()
            mediaMuxer = null
            muxerTrackIndex = -1
            muxerStarted = false
        }
    }
}
