package com.example.audiocapture

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.*
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.util.Log
import android.view.Surface
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class ScreenRecordService : Service() {

    companion object {
        private const val TAG = "ScreenRecordService"
        private const val CHANNEL_ID = "ScreenRecordServiceChannel"
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null

    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var mediaMuxer: MediaMuxer? = null

    private var audioRecord: AudioRecord? = null
    private var audioRecordThread: Thread? = null

    private var virtualDisplayInputSurface: Surface? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false

    private var isRecording = AtomicBoolean(false)
    private lateinit var outputFilePath: String

    private var width = 0
    private var height = 0

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra("resultCode", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data = intent?.getParcelableExtra<Intent>("data")

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForeground(1, createNotification())

        val metrics = resources.displayMetrics
        width = metrics.widthPixels
        height = metrics.heightPixels
        val density = metrics.densityDpi

        outputFilePath = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "screen_record_${System.currentTimeMillis()}.mp4"
        ).absolutePath

        val mediaProjectionManager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mediaProjectionManager.getMediaProjection(resultCode, data)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                super.onStop()
                Log.i(TAG, "MediaProjection stopped")
                stopRecording()
                stopSelf()
            }
        }, null)

        try {
            prepareVideoEncoder()
            prepareAudioEncoder()
            setupVirtualDisplay(density)
            prepareMediaMuxer()

            startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start recording: ${e.message}")
            stopSelf()
        }

        return START_STICKY
    }

    override fun onDestroy() {
        stopRecording()
        releaseResources()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun prepareVideoEncoder() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

        videoEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        videoEncoder!!.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

        virtualDisplayInputSurface = videoEncoder!!.createInputSurface()
        videoEncoder!!.start()
    }

    private fun prepareAudioEncoder() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) throw IllegalStateException("Audio capture requires Android 10+")

        val sampleRate = 44100
        val channelCount = 1

        val audioFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount)
        audioFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        audioFormat.setInteger(MediaFormat.KEY_BIT_RATE, 128000)
        audioFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)

        audioEncoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        audioEncoder!!.configure(audioFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        audioEncoder!!.start()

        val playbackCaptureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .build()

        val minBufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        if (ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            // TODO: Consider calling
            //    ActivityCompat#requestPermissions
            // here to request the missing permissions, and then overriding
            //   public void onRequestPermissionsResult(int requestCode, String[] permissions,
            //                                          int[] grantResults)
            // to handle the case where the user grants the permission. See the documentation
            // for ActivityCompat#requestPermissions for more details.
//            return
        }
        audioRecord = AudioRecord.Builder()
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBufferSize)
            .setAudioPlaybackCaptureConfig(playbackCaptureConfig)
            .build()
    }

    private fun setupVirtualDisplay(density: Int) {
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "ScreenRecordService",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            virtualDisplayInputSurface,
            null,
            null
        )
    }

    private fun prepareMediaMuxer() {
        mediaMuxer = MediaMuxer(outputFilePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    private fun startRecording() {
        isRecording.set(true)
        startAudioCapture()
        drainVideoEncoder()
    }

    private fun stopRecording() {
        isRecording.set(false)

        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord: ${e.message}")
        }

        try {
            videoEncoder?.stop()
            videoEncoder?.release()
            audioEncoder?.stop()
            audioEncoder?.release()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping codecs: ${e.message}")
        }

        virtualDisplay?.release()
        mediaProjection?.stop()

        try {
            if (muxerStarted) {
                mediaMuxer?.stop()
                mediaMuxer?.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping muxer: ${e.message}")
        }
    }

    private fun releaseResources() {
        videoEncoder = null
        audioEncoder = null
        mediaMuxer = null
        audioRecord = null
        mediaProjection = null
        virtualDisplay = null
        virtualDisplayInputSurface?.release()
        virtualDisplayInputSurface = null
    }

    private fun startAudioCapture() {
        audioRecord?.startRecording()

        audioRecordThread = Thread {
            val buffer = ByteArray(2048)
            val bufferInfo = MediaCodec.BufferInfo()

            while (isRecording.get()) {
                val readBytes = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                if (readBytes > 0) {
                    val inputBufferId = audioEncoder!!.dequeueInputBuffer(10_000)
                    if (inputBufferId >= 0) {
                        audioEncoder!!.getInputBuffer(inputBufferId)?.apply {
                            clear()
                            put(buffer, 0, readBytes)
                        }
                        audioEncoder!!.queueInputBuffer(inputBufferId, 0, readBytes, System.nanoTime() / 1000, 0)
                    }
                }

                while (true) {
                    val outputIndex = audioEncoder!!.dequeueOutputBuffer(bufferInfo, 0)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            audioTrackIndex = mediaMuxer!!.addTrack(audioEncoder!!.outputFormat)
                            startMuxerIfReady()
                        }
                        outputIndex >= 0 -> {
                            val encodedData = audioEncoder!!.getOutputBuffer(outputIndex)
                            encodedData?.let {
                                if (bufferInfo.size != 0 && muxerStarted) {
                                    it.position(bufferInfo.offset)
                                    it.limit(bufferInfo.offset + bufferInfo.size)
                                    mediaMuxer?.writeSampleData(audioTrackIndex, it, bufferInfo)
                                }
                                audioEncoder!!.releaseOutputBuffer(outputIndex, false)
                            }
                        }
                    }
                }
            }

            // Send EOS when finishing
            val inputId = audioEncoder!!.dequeueInputBuffer(-1)
            if (inputId >= 0) {
                audioEncoder!!.queueInputBuffer(inputId, 0, 0, System.nanoTime() / 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
        }
        audioRecordThread?.start()
    }

    private fun drainVideoEncoder() {
        Thread {
            val bufferInfo = MediaCodec.BufferInfo()
            while (isRecording.get()) {
                val outputIndex = videoEncoder!!.dequeueOutputBuffer(bufferInfo, 10_000)

                when {
                    outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                    outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        videoTrackIndex = mediaMuxer!!.addTrack(videoEncoder!!.outputFormat)
                        startMuxerIfReady()
                    }
                    outputIndex >= 0 -> {
                        val encodedData = videoEncoder!!.getOutputBuffer(outputIndex)
                        encodedData?.let {
                            if (bufferInfo.size != 0 && muxerStarted) {
                                it.position(bufferInfo.offset)
                                it.limit(bufferInfo.offset + bufferInfo.size)
                                mediaMuxer?.writeSampleData(videoTrackIndex, it, bufferInfo)
                            }
                            videoEncoder!!.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }

            // Send EOS
            val outputIndex = videoEncoder!!.dequeueOutputBuffer(bufferInfo, -1)
            if (outputIndex >= 0) {
                videoEncoder!!.releaseOutputBuffer(outputIndex, false)
            }
        }.start()
    }

    private fun startMuxerIfReady() {
        synchronized(this) {
            if (videoTrackIndex != -1 && audioTrackIndex != -1 && !muxerStarted) {
                mediaMuxer?.start()
                muxerStarted = true
            }
        }
    }

    private fun createNotification(): Notification {
        val notificationIntent = Intent(this, MainActivity::class.java)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pendingIntent = PendingIntent.getActivity(this, 0, notificationIntent, flags)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Screen Recording")
            .setContentText("Recording in progress…\nSaved to Downloads")
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Screen Recording Service Channel",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }
}
