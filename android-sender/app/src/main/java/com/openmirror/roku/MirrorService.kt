package com.openmirror.roku

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.coroutineContext
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class MirrorService : Service() {

    companion object {
        const val ACTION_START = "com.openmirror.roku.START"
        const val ACTION_STOP = "com.openmirror.roku.STOP"
        const val ACTION_SWITCH_MODE = "com.openmirror.roku.SWITCH_MODE"
        const val ACTION_STATE = "com.openmirror.roku.STATE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_ROKU_IP = "roku_ip"
        const val EXTRA_MODE = "mirror_mode"
        const val EXTRA_FAST_AUDIO = "fast_audio"
        const val MODE_HLS = "hls"
        const val MODE_FAST = "fast"
        const val EXTRA_RUNNING = "running"
        const val EXTRA_MESSAGE = "message"

        @Volatile var isActive: Boolean = false
        @Volatile var activeMessage: String = "Ready"

        private const val CHANNEL_ID = "openmirror_channel"
        private const val NOTIF_ID = 1001
        private const val TAG = "OpenMirror"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val isStreaming = AtomicBoolean(false)

    private var rokuIp: String = ""
    private var mirrorMode: String = MODE_HLS
    private var fastAudioEnabled: Boolean = false
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var lastJpegNs: Long = 0L
    @Volatile private var fastFrameIntervalNs: Long = 33_000_000L
    @Volatile private var fastJpegQuality: Int = 60
    @Volatile private var currentHlsBitrate: Int = 2_000_000
    private var hlsServer: HlsServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var muxerJob: Job? = null
    private var audioJob: Job? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var currentWidth = 0
    private var currentHeight = 0
    private var currentDensity = 0
    private var lastIsLandscape = false
    @Volatile private var pendingDiscontinuity = false
    @Volatile private var launchedRoku = false
    @Volatile private var videoBaseUs = -1L
    @Volatile private var audioEpochNs = -1L
    @Volatile private var firstVideoWritten = false
    private var serverPort = 8765

    private val tsMuxer = TsMuxer()
    private val muxerLock = Any()
    private val rotateMutex = Mutex()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopMirroring()
                stopSelf()
            }
            ACTION_SWITCH_MODE -> {
                if (isStreaming.get()) {
                    val newMode = intent.getStringExtra(EXTRA_MODE) ?: mirrorMode
                    val newFastAudio = intent.getBooleanExtra(EXTRA_FAST_AUDIO, fastAudioEnabled)
                    scope.launch {
                        switchModeLive(newMode, newFastAudio)
                    }
                }
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val resultData: Intent? = intent.getParcelableExtra(EXTRA_RESULT_DATA)
                val targetIp = intent.getStringExtra(EXTRA_ROKU_IP).orEmpty()
                val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_HLS
                val fastAudio = intent.getBooleanExtra(EXTRA_FAST_AUDIO, false)
                if (resultData != null && targetIp.isNotEmpty()) {
                    startForegroundCompat()
                    startMirroring(resultCode, resultData, targetIp, mode, fastAudio)
                } else {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "OpenMirror", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stopIntent = Intent(this, MirrorService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OpenMirror Active")
            .setContentText("Mirroring screen to Roku TV")
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopPi)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMirroring(
        resultCode: Int,
        resultData: Intent,
        targetIp: String,
        mode: String,
        fastAudio: Boolean
    ) {
        if (isStreaming.getAndSet(true)) return
        rokuIp = targetIp
        mirrorMode = mode
        fastAudioEnabled = fastAudio

        val wifiMgr = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiLock = wifiMgr.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "OpenMirror:WifiLock").apply {
            setReferenceCounted(false)
            try { acquire() } catch (_: Exception) {}
        }

        val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = pm.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            broadcastState(false, "Screen capture permission failed")
            stopSelf()
            return
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopMirroring()
                stopSelf()
            }
        }, null)

        val (width, height, density) = readScaledDisplaySize()
        Log.i(TAG, "Starting mirror ($mode) to $targetIp at ${width}x${height} @ ${density}dpi")
        currentWidth = width
        currentHeight = height
        currentDensity = density
        lastIsLandscape = width > height
        launchedRoku = false
        pendingDiscontinuity = false
        videoBaseUs = -1L
        audioEpochNs = -1L
        firstVideoWritten = false

        val server = HlsServer(8765)
        val port = server.start()
        server.updateDimensions(width, height)
        server.onLinkQualityChanged = { quality, avgMs ->
            adaptToNetworkQuality(quality, avgMs)
        }
        serverPort = port
        hlsServer = server

        if (mode == MODE_FAST) {
            val ht = HandlerThread("OpenMirrorImageThread").apply { start() }
            imageThread = ht
            val reader = createFastImageReader(width, height, server, port, targetIp, Handler(ht.looper))
            imageReader = reader
            virtualDisplay = projection.createVirtualDisplay(
                "OpenMirrorDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                null
            )
            audioEpochNs = System.nanoTime()
            if (fastAudioEnabled) {
                val hasAudioPerm = ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasAudioPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setupAudioCapture(projection)
                }
            }
            registerOrientationListener()
            broadcastState(true, if (fastAudioEnabled) "Fast Mode + TV Audio -> $targetIp" else "Fast Mode -> $targetIp")
            return
        }

        val (vCodec, inputSurface) = createVideoEncoder(width, height)
        videoEncoder = vCodec

        virtualDisplay = projection.createVirtualDisplay(
            "OpenMirrorDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            inputSurface,
            null,
            null
        )

        registerOrientationListener()

        val hasAudioPerm = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (hasAudioPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tsMuxer.hasAudio = setupAudioCapture(projection)
        } else {
            tsMuxer.hasAudio = false
        }

        muxerJob = scope.launch {
            runEncoderLoop(vCodec, server, port, targetIp)
        }
    }

    private fun readScaledDisplaySize(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        // Cap BOTH axes to 1280x720 so portrait height never exceeds Roku H.264 decoder max height
        val scale = minOf(1280f / dm.widthPixels, 720f / dm.heightPixels, 1f)
        val w = (((dm.widthPixels * scale).toInt() / 16) * 16).coerceAtLeast(16)
        val h = (((dm.heightPixels * scale).toInt() / 16) * 16).coerceAtLeast(16)
        return Triple(w, h, dm.densityDpi)
    }

    private fun createVideoEncoder(width: Int, height: Int): Pair<MediaCodec, Surface> {
        val vFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 2_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 33_333L)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
        }
        val vCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        vCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = vCodec.createInputSurface()
        vCodec.start()
        return vCodec to inputSurface
    }

    private fun registerOrientationListener() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY || !isStreaming.get()) return
                val (newW, newH, newDensity) = readScaledDisplaySize()
                val isLand = newW > newH
                if (isLand == lastIsLandscape && newW == currentWidth && newH == currentHeight) return
                lastIsLandscape = isLand
                currentWidth = newW
                currentHeight = newH
                currentDensity = newDensity
                scope.launch {
                    rotateVideoEncoder(newW, newH, newDensity)
                }
            }
        }
        displayListener = listener
        dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
    }

    private fun adaptToNetworkQuality(quality: HlsServer.LinkQuality, avgMs: Long) {
        if (!isStreaming.get()) return
        when (quality) {
            HlsServer.LinkQuality.EXCELLENT -> {
                fastFrameIntervalNs = 33_000_000L // ~30 fps
                fastJpegQuality = 60
                updateHlsBitrate(2_000_000)
                if (launchedRoku) {
                    val tag = if (mirrorMode == MODE_FAST) "Fast Mode" else "Video+Audio"
                    broadcastState(true, "$tag • Wi-Fi: Great (${avgMs}ms)")
                }
            }
            HlsServer.LinkQuality.FAIR -> {
                fastFrameIntervalNs = 50_000_000L // ~20 fps
                fastJpegQuality = 48
                updateHlsBitrate(1_250_000)
                if (launchedRoku) {
                    val tag = if (mirrorMode == MODE_FAST) "Fast Mode" else "Video+Audio"
                    broadcastState(true, "$tag • Wi-Fi: Fair — auto-tuned (${avgMs}ms)")
                }
            }
            HlsServer.LinkQuality.CONGESTED -> {
                fastFrameIntervalNs = 83_000_000L // ~12 fps
                fastJpegQuality = 36
                updateHlsBitrate(750_000)
                if (launchedRoku) {
                    val tag = if (mirrorMode == MODE_FAST) "Fast Mode" else "Video+Audio"
                    broadcastState(true, "$tag • Wi-Fi lag detected — smoothing (${avgMs}ms)")
                }
            }
        }
    }

    private fun updateHlsBitrate(targetBitrate: Int) {
        if (mirrorMode != MODE_HLS || currentHlsBitrate == targetBitrate) return
        currentHlsBitrate = targetBitrate
        val b = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, targetBitrate)
        }
        try {
            videoEncoder?.setParameters(b)
            Log.i(TAG, "Adaptive bitrate -> ${targetBitrate / 1000} kbps")
        } catch (_: Exception) {
        }
    }

    private fun createFastImageReader(
        width: Int,
        height: Int,
        server: HlsServer,
        port: Int,
        targetIp: String,
        handler: Handler
    ): ImageReader {
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        val baos = ByteArrayOutputStream(64 * 1024)
        var reusableBmp: Bitmap? = null
        reader.setOnImageAvailableListener({ r ->
            val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.nanoTime()
                // Adaptive frame interval (30fps -> 20fps -> 12fps) based on live LAN latency
                if (now - lastJpegNs < fastFrameIntervalNs && server.hasJpegFrame()) return@setOnImageAvailableListener
                lastJpegNs = now

                val plane = img.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val bmpWidth = width + (rowStride - pixelStride * width) / pixelStride
                var bmp = reusableBmp
                if (bmp == null || bmp.isRecycled || bmp.width != bmpWidth || bmp.height != height) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(bmpWidth, height, Bitmap.Config.ARGB_8888)
                    reusableBmp = bmp
                }
                bmp.copyPixelsFromBuffer(buffer)
                val toEncode = if (bmpWidth > width) Bitmap.createBitmap(bmp, 0, 0, width, height) else bmp
                baos.reset()
                toEncode.compress(Bitmap.CompressFormat.JPEG, fastJpegQuality, baos)
                server.updateJpegFrame(baos.toByteArray())
                if (toEncode !== bmp) toEncode.recycle()

                if (!launchedRoku) {
                    launchedRoku = true
                    val lanIp = getLocalIpv4() ?: "127.0.0.1"
                    val frameUrl = "http://$lanIp:$port/frame.jpg"
                    val audioUrl = if (fastAudioEnabled) "http://$lanIp:$port/audio.wav" else null
                    Log.i(TAG, "Launching Roku Fast Mode $targetIp -> $frameUrl (audio=$audioUrl)")
                    scope.launch(Dispatchers.IO) {
                        val ok = RokuDiscovery.launchReceiver(targetIp, frameUrl, MODE_FAST, audioUrl)
                        Log.i(TAG, "Roku Fast Mode launch=$ok")
                        val label = if (fastAudioEnabled) "Fast Mode + TV Audio -> $targetIp" else "Fast Mode -> $targetIp"
                        broadcastState(true, if (ok) label else "Waiting for Roku ($frameUrl)")
                    }
                }
            } catch (_: Exception) {
            } finally {
                img.close()
            }
        }, handler)
        return reader
    }

    private suspend fun switchModeLive(newMode: String, newFastAudio: Boolean) = rotateMutex.withLock {
        if (!isStreaming.get()) return@withLock
        if (newMode == mirrorMode && newFastAudio == fastAudioEnabled) return@withLock
        val projection = mediaProjection ?: return@withLock
        val server = hlsServer ?: return@withLock

        Log.i(TAG, "Hot-switching mode: $mirrorMode(audio=$fastAudioEnabled) -> $newMode(audio=$newFastAudio)")
        broadcastState(true, "Switching mode...")

        // Tear down active video/audio pipelines safely while keeping MediaProjection + VirtualDisplay alive
        val oldJob = muxerJob
        val oldAudioJob = audioJob
        muxerJob = null
        audioJob = null
        oldJob?.cancel()
        oldAudioJob?.cancel()
        try { virtualDisplay?.surface = null } catch (_: Exception) {}
        try { videoEncoder?.signalEndOfInputStream() } catch (_: Exception) {}
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { oldJob?.join() } catch (_: Exception) {}
        try { oldAudioJob?.join() } catch (_: Exception) {}
        try { videoEncoder?.stop(); videoEncoder?.release(); videoEncoder = null } catch (_: Exception) {}
        try { audioRecord?.release(); audioRecord = null } catch (_: Exception) {}
        try { audioEncoder?.stop(); audioEncoder?.release(); audioEncoder = null } catch (_: Exception) {}
        try { imageReader?.close(); imageReader = null } catch (_: Exception) {}
        try { imageThread?.quitSafely(); imageThread = null } catch (_: Exception) {}

        server.clearStreamState()
        mirrorMode = newMode
        fastAudioEnabled = newFastAudio
        launchedRoku = false
        pendingDiscontinuity = false
        videoBaseUs = -1L
        audioEpochNs = -1L
        firstVideoWritten = false

        val (width, height, density) = readScaledDisplaySize()
        currentWidth = width
        currentHeight = height
        currentDensity = density
        server.updateDimensions(width, height)

        if (newMode == MODE_FAST) {
            val ht = HandlerThread("OpenMirrorImageThread").apply { start() }
            imageThread = ht
            val reader = createFastImageReader(width, height, server, serverPort, rokuIp, Handler(ht.looper))
            imageReader = reader
            virtualDisplay?.resize(width, height, density)
            virtualDisplay?.surface = reader.surface
            audioEpochNs = System.nanoTime()
            if (fastAudioEnabled) {
                val hasAudioPerm = ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasAudioPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setupAudioCapture(projection)
                }
            }
            broadcastState(true, if (fastAudioEnabled) "Fast Mode + TV Audio -> $rokuIp" else "Fast Mode -> $rokuIp")
        } else {
            val (vCodec, inputSurface) = createVideoEncoder(width, height)
            videoEncoder = vCodec
            virtualDisplay?.resize(width, height, density)
            virtualDisplay?.surface = inputSurface
            val hasAudioPerm = ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            tsMuxer.hasAudio = if (hasAudioPerm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setupAudioCapture(projection)
            } else {
                false
            }
            muxerJob = scope.launch {
                runEncoderLoop(vCodec, server, serverPort, rokuIp)
            }
        }
    }

    private suspend fun rotateVideoEncoder(newW: Int, newH: Int, newDensity: Int) = rotateMutex.withLock {
        if (!isStreaming.get()) return@withLock
        val server = hlsServer ?: return@withLock
        server.updateDimensions(newW, newH)

        if (mirrorMode == MODE_FAST) {
            val ht = imageThread ?: return@withLock
            val oldReader = imageReader
            val newReader = createFastImageReader(newW, newH, server, serverPort, rokuIp, Handler(ht.looper))
            imageReader = newReader
            virtualDisplay?.resize(newW, newH, newDensity)
            virtualDisplay?.surface = newReader.surface
            try { oldReader?.close() } catch (_: Exception) {}
            Log.i(TAG, "Rotated Fast Mode to ${newW}x${newH}")
            return@withLock
        }

        val oldJob = muxerJob
        val oldCodec = videoEncoder
        muxerJob = null
        oldJob?.cancel()
        try { oldCodec?.signalEndOfInputStream() } catch (_: Exception) {}
        try { oldJob?.join() } catch (_: Exception) {}
        try { oldCodec?.stop(); oldCodec?.release() } catch (_: Exception) {}

        if (!isStreaming.get()) return@withLock

        val (newCodec, newSurface) = createVideoEncoder(newW, newH)
        videoEncoder = newCodec
        virtualDisplay?.resize(newW, newH, newDensity)
        virtualDisplay?.surface = newSurface
        pendingDiscontinuity = true

        muxerJob = scope.launch {
            runEncoderLoop(newCodec, server, serverPort, rokuIp)
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupAudioCapture(projection: MediaProjection): Boolean {
        return try {
            val sampleRate = 48000
            val channelConfig = AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)

            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val recorder = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(captureConfig)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelConfig)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 8192))
                .build()

            if (mirrorMode == MODE_FAST) {
                recorder.startRecording()
                audioRecord = recorder
                audioJob = scope.launch(Dispatchers.IO) {
                    val pcmBuf = ByteArray(4096)
                    try {
                        while (isStreaming.get() && coroutineContext.isActive) {
                            val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                            if (read > 0) {
                                hlsServer?.pushAudioPcm(pcmBuf, read)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                return true
            }

            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            recorder.startRecording()

            audioRecord = recorder
            audioEncoder = aCodec

            audioJob = scope.launch(Dispatchers.IO) {
                val pcmBuf = ByteArray(4096)
                val info = MediaCodec.BufferInfo()
                try {
                    while (isStreaming.get() && coroutineContext.isActive) {
                        val read = recorder.read(pcmBuf, 0, pcmBuf.size)
                        if (read > 0) {
                            val epoch = audioEpochNs
                            if (epoch > 0L) {
                                val inIdx = aCodec.dequeueInputBuffer(10_000)
                                if (inIdx >= 0) {
                                    val inBuf = aCodec.getInputBuffer(inIdx) ?: continue
                                    inBuf.clear()
                                    inBuf.put(pcmBuf, 0, read)
                                    val ptsUs = 100_000L + ((System.nanoTime() - epoch) / 1000L).coerceAtLeast(0L)
                                    aCodec.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                                }
                            }
                        }
                        var outIdx = aCodec.dequeueOutputBuffer(info, 0)
                        while (outIdx >= 0) {
                            if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                                val outBuf = aCodec.getOutputBuffer(outIdx) ?: break
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val rawAac = ByteArray(info.size)
                                outBuf.get(rawAac)
                                val adts = addAdtsHeader(rawAac)
                                if (firstVideoWritten) {
                                    synchronized(muxerLock) {
                                        tsMuxer.writeAudioFrame(adts, info.presentationTimeUs)
                                    }
                                }
                            }
                            aCodec.releaseOutputBuffer(outIdx, false)
                            outIdx = aCodec.dequeueOutputBuffer(info, 0)
                        }
                    }
                } catch (_: Exception) {
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun addAdtsHeader(aacFrame: ByteArray): ByteArray {
        val packetLen = aacFrame.size + 7
        val adts = ByteArray(packetLen)
        val profile = 2 // AAC LC
        val freqIdx = 3 // 48000 Hz
        val chanCfg = 2 // Stereo
        adts[0] = 0xFF.toByte()
        adts[1] = 0xF1.toByte() // MPEG-4 AAC, no CRC
        adts[2] = (((profile - 1) shl 6) + (freqIdx shl 2) + (chanCfg ushr 2)).toByte()
        adts[3] = (((chanCfg and 3) shl 6) + (packetLen ushr 11)).toByte()
        adts[4] = ((packetLen and 0x7FF) ushr 3).toByte()
        adts[5] = (((packetLen and 7) shl 5) + 0x1F).toByte()
        adts[6] = 0xFC.toByte()
        System.arraycopy(aacFrame, 0, adts, 7, aacFrame.size)
        return adts
    }

    private suspend fun runEncoderLoop(
        vCodec: MediaCodec,
        server: HlsServer,
        port: Int,
        targetIp: String
    ) {
        val info = MediaCodec.BufferInfo()
        var spsPps: ByteArray? = null
        var lastKeyPayload: ByteArray? = null
        var segmentStartUs = -1L
        var segmentStartWallNs = System.nanoTime()
        var lastPtsUs = 100_000L
        var lastSyncReqNs = System.nanoTime()
        val syncBundle = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }

        synchronized(muxerLock) { tsMuxer.startNewSegment() }
        if (!launchedRoku) {
            broadcastState(true, "Starting stream...")
        }

        while (isStreaming.get() && coroutineContext.isActive) {
            val nowNs = System.nanoTime()
            if (nowNs - lastSyncReqNs >= 1_000_000_000L) {
                lastSyncReqNs = nowNs
                try { vCodec.setParameters(syncBundle) } catch (_: Exception) {}
            }

            // Static-screen keepalive: if VirtualDisplay stops emitting frames while idle,
            // emit a fresh 1.2s segment using the last keyframe so Roku NEVER stalls or buffers.
            val wallElapsedSec = (nowNs - segmentStartWallNs) / 1_000_000_000.0
            val savedKey = lastKeyPayload
            if (savedKey != null && wallElapsedSec >= 0.98 && audioEpochNs > 0L) {
                val synthPtsUs = maxOf(
                    lastPtsUs + 33_333L,
                    100_000L + ((nowNs - audioEpochNs) / 1000L).coerceAtLeast(0L)
                )
                val finished = synchronized(muxerLock) {
                    val bytes = tsMuxer.finishSegment()
                    tsMuxer.startNewSegment()
                    tsMuxer.writeVideoFrame(savedKey, synthPtsUs, true)
                    firstVideoWritten = true
                    bytes
                }
                val disc = pendingDiscontinuity
                pendingDiscontinuity = false
                val segIdx = server.pushSegment(wallElapsedSec, finished, discontinuity = disc)
                Log.i(TAG, "Pushed seg_$segIdx (keepalive ${String.format("%.2f", wallElapsedSec)}s, ${finished.size}B)")
                segmentStartWallNs = nowNs
                segmentStartUs = synthPtsUs
                lastPtsUs = synthPtsUs
                maybeLaunchRoku(server, port, targetIp)
            }

            val outIdx = try {
                vCodec.dequeueOutputBuffer(info, 25_000)
            } catch (_: IllegalStateException) {
                break
            }
            if (outIdx >= 0) {
                val buf: ByteBuffer = vCodec.getOutputBuffer(outIdx) ?: continue
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val frame = ByteArray(info.size)
                buf.get(frame)
                vCodec.releaseOutputBuffer(outIdx, false)

                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    spsPps = frame
                    continue
                }

                if (videoBaseUs < 0L) {
                    videoBaseUs = info.presentationTimeUs
                    audioEpochNs = System.nanoTime()
                    segmentStartWallNs = audioEpochNs
                }
                val normPtsUs = maxOf(
                    lastPtsUs + 1_000L,
                    100_000L + (info.presentationTimeUs - videoBaseUs).coerceAtLeast(0L)
                )
                lastPtsUs = normPtsUs

                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                if (segmentStartUs < 0L) segmentStartUs = normPtsUs

                val hasInlineSps = frame.size >= 5 && frame[0].toInt() == 0 && frame[1].toInt() == 0 &&
                    ((frame[2].toInt() == 0 && frame[3].toInt() == 1 && (frame[4].toInt() and 0x1F) == 7) ||
                        (frame[2].toInt() == 1 && (frame[3].toInt() and 0x1F) == 7))

                val payload = if (isKey && spsPps != null && !hasInlineSps) {
                    ByteArray(spsPps!!.size + frame.size).also {
                        System.arraycopy(spsPps!!, 0, it, 0, spsPps!!.size)
                        System.arraycopy(frame, 0, it, spsPps!!.size, frame.size)
                    }
                } else {
                    frame
                }
                if (isKey) lastKeyPayload = payload

                val elapsedSec = (normPtsUs - segmentStartUs) / 1_000_000.0
                if (isKey && elapsedSec >= 0.90) {
                    val finished = synchronized(muxerLock) {
                        val bytes = tsMuxer.finishSegment()
                        tsMuxer.startNewSegment()
                        tsMuxer.writeVideoFrame(payload, normPtsUs, true)
                        firstVideoWritten = true
                        bytes
                    }
                    val disc = pendingDiscontinuity
                    pendingDiscontinuity = false
                    val segIdx = server.pushSegment(elapsedSec, finished, discontinuity = disc)
                    Log.i(TAG, "Pushed seg_$segIdx (${String.format("%.2f", elapsedSec)}s, ${finished.size}B, disc=$disc)")
                    segmentStartUs = normPtsUs
                    segmentStartWallNs = System.nanoTime()
                    maybeLaunchRoku(server, port, targetIp)
                } else {
                    synchronized(muxerLock) {
                        tsMuxer.writeVideoFrame(payload, normPtsUs, isKey)
                        firstVideoWritten = true
                    }
                }
            }
        }
    }

    private fun maybeLaunchRoku(server: HlsServer, port: Int, targetIp: String) {
        if (!launchedRoku && server.segmentCount() >= 2) {
            launchedRoku = true
            val lanIp = getLocalIpv4() ?: "127.0.0.1"
            val streamUrl = "http://$lanIp:$port/master.m3u8"
            Log.i(TAG, "Launching Roku $targetIp -> $streamUrl")
            scope.launch(Dispatchers.IO) {
                val ok = RokuDiscovery.launchReceiver(targetIp, streamUrl, MODE_HLS)
                Log.i(TAG, "Roku launch result=$ok")
                broadcastState(true, if (ok) "Mirroring to $targetIp" else "Waiting for Roku ($streamUrl)")
            }
        }
    }

    private fun getLocalIpv4(): String? {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (addr in iface.inetAddresses) {
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    return addr.hostAddress
                }
            }
        }
        return null
    }

    private fun stopMirroring() {
        if (!isStreaming.getAndSet(false)) return
        val ip = rokuIp
        if (ip.isNotEmpty()) {
            CoroutineScope(Dispatchers.IO).launch { RokuDiscovery.stopReceiver(ip) }
        }
        displayListener?.let {
            (getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(it)
            displayListener = null
        }
        muxerJob?.cancel()
        audioJob?.cancel()
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close(); imageReader = null } catch (_: Exception) {}
        try { imageThread?.quitSafely(); imageThread = null } catch (_: Exception) {}
        try { videoEncoder?.stop(); videoEncoder?.release() } catch (_: Exception) {}
        try { audioRecord?.stop(); audioRecord?.release() } catch (_: Exception) {}
        try { audioEncoder?.stop(); audioEncoder?.release() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        hlsServer?.stop()
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        multicastLock?.let { if (it.isHeld) it.release() }
        broadcastState(false, "Ready")
    }

    private fun broadcastState(running: Boolean, msg: String) {
        isActive = running
        activeMessage = msg
        val intent = Intent(ACTION_STATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, running)
            putExtra(EXTRA_MESSAGE, msg)
        }
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        stopMirroring()
        scope.cancel()
        super.onDestroy()
    }
}
