package com.luminaflex.engine.host

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.engine.encode.AndroidHardwareVideoEncoder
import com.luminaflex.engine.platform.resolveHostCertPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.koin.java.KoinJavaComponent.getKoin

class AndroidHostService :
    Service(),
    KoinComponent {
    private val hostManager: HostSessionManager by inject()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var encoder: AndroidHardwareVideoEncoder? = null
    private val hostAudioCapture = AndroidHostAudioCapture()
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val notificationController = HostNotificationController(this)
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var notificationJob: Job? = null
    private var streamConfigJob: Job? = null
    private var liveNotificationEnabled = true

    private var lastFrames = 0L
    private var lastFpsSampleMs = 0L
    private var estimatedFps = 0
    private var lockedFps = 60
    private var frameIntervalNs = 16_666_666L
    private var nextFrameDeadlineNs = 0L
    private var appliedBitrateKbps = 12_000

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopStreaming()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // A re-delivered start intent while already streaming must tear down the
        // previous capture chain first, or its ImageReader/encoder/HandlerThread
        // leak (mirrors AndroidHostAudioCapture.start's stop-first pattern).
        if (projection != null || hostManager.state.value.running) {
            stopStreaming()
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1

        // Sticky restart after process death: no consent token survives, and
        // Android 14+ requires fresh MediaProjection consent for the FGS type,
        // so a restart cannot resume streaming — just shut down cleanly.
        if (intent == null || resultCode == -1) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultData =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(EXTRA_RESULT_DATA)
            } ?: return START_NOT_STICKY
        val bindAddr = intent.getStringExtra(EXTRA_BIND_ADDR) ?: "0.0.0.0:4433"
        val fps = intent.getIntExtra(EXTRA_FPS, 60)
        val maxWidth = intent.getIntExtra(EXTRA_MAX_WIDTH, 1920)
        val maxHeight = intent.getIntExtra(EXTRA_MAX_HEIGHT, 1080)
        val bitrateKbps = intent.getIntExtra(EXTRA_BITRATE_KBPS, 12_000)
        liveNotificationEnabled = intent.getBooleanExtra(EXTRA_LIVE_NOTIFICATION, true)
        val mdnsAdvertise = intent.getBooleanExtra(EXTRA_MDNS_ADVERTISE, true)
        val advertiseHostId =
            intent
                .getStringExtra(EXTRA_ADVERTISE_HOST_ID)
                .orEmpty()
                .ifBlank { "lumina-android" }
        // E2EE credential (relay device password / access code): explicit extra
        // wins, otherwise fall back to the app config so sticky restarts after
        // process death still present a credential to viewers.
        val e2eeCredential =
            intent
                .getStringExtra(EXTRA_E2EE_CREDENTIAL)
                ?.takeIf { it.isNotBlank() }
                ?: hostCredentialFromConfig()
        val advertiseHostName =
            intent
                .getStringExtra(EXTRA_ADVERTISE_HOST_NAME)
                .orEmpty()
                .ifBlank { "Android device" }

        val initialState =
            HostSessionState(
                running = true,
                bindAddress = bindAddr,
                startedAtEpochMs = System.currentTimeMillis(),
            )
        startForeground(
            NOTIFICATION_ID,
            notificationController.build(
                state = initialState,
                liveUpdates = liveNotificationEnabled,
                estimatedFps = 0,
                openAppIntent = openAppPendingIntent(),
                stopIntent = stopPendingIntent(),
            ),
        )
        lockedFps = fps.coerceIn(1, 120)
        frameIntervalNs = 1_000_000_000L / lockedFps
        appliedBitrateKbps = bitrateKbps
        startNotificationUpdates()
        startStreamConfigSync()
        startProjection(
            resultCode = resultCode,
            resultData = resultData,
            bindAddr = bindAddr,
            fps = fps,
            maxWidth = maxWidth,
            maxHeight = maxHeight,
            bitrateKbps = bitrateKbps,
            mdnsAdvertise = mdnsAdvertise,
            advertiseHostId = advertiseHostId,
            advertiseHostName = advertiseHostName,
            e2eeCredential = e2eeCredential,
        )
        return START_STICKY
    }

    override fun onDestroy() {
        streamConfigJob?.cancel()
        notificationJob?.cancel()
        serviceScope.cancel()
        notificationController.cancel(NOTIFICATION_ID)
        stopStreaming()
        super.onDestroy()
    }

    private fun startNotificationUpdates() {
        notificationJob?.cancel()
        notificationJob =
            serviceScope.launch {
                while (isActive) {
                    val state = hostManager.state.value
                    if (state.running) {
                        updateEstimatedFps(state)
                        val notification =
                            notificationController.build(
                                state = state,
                                liveUpdates = liveNotificationEnabled,
                                estimatedFps = estimatedFps,
                                openAppIntent = openAppPendingIntent(),
                                stopIntent = stopPendingIntent(),
                            )
                        notificationController.update(NOTIFICATION_ID, notification)
                    }
                    delay(if (liveNotificationEnabled) 1_000 else 5_000)
                }
            }
    }

    private fun startStreamConfigSync() {
        streamConfigJob?.cancel()
        streamConfigJob =
            serviceScope.launch {
                while (isActive) {
                    val config = hostManager.streamConfig()
                    lockedFps = config.maxFps.coerceIn(1, 120)
                    frameIntervalNs = 1_000_000_000L / lockedFps
                    if (config.bitrateKbps != appliedBitrateKbps) {
                        appliedBitrateKbps = config.bitrateKbps
                        encoder?.updateBitrate(config.bitrateKbps * 1000)
                    }
                    delay(500)
                }
            }
    }

    private fun shouldEmitFrame(): Boolean {
        val now = SystemClock.elapsedRealtimeNanos()
        if (nextFrameDeadlineNs == 0L) {
            nextFrameDeadlineNs = now
        }
        if (now < nextFrameDeadlineNs) {
            return false
        }
        nextFrameDeadlineNs = now + frameIntervalNs
        return true
    }

    private fun updateEstimatedFps(state: HostSessionState) {
        val now = SystemClock.elapsedRealtime()
        if (lastFpsSampleMs == 0L) {
            lastFpsSampleMs = now
            lastFrames = state.framesSent
            return
        }
        val elapsed = now - lastFpsSampleMs
        if (elapsed < 900) return
        val delta = state.framesSent - lastFrames
        estimatedFps = ((delta * 1000) / elapsed).toInt().coerceAtLeast(0)
        lastFrames = state.framesSent
        lastFpsSampleMs = now
    }

    private fun startProjection(
        resultCode: Int,
        resultData: Intent,
        bindAddr: String,
        fps: Int,
        maxWidth: Int,
        maxHeight: Int,
        bitrateKbps: Int,
        mdnsAdvertise: Boolean,
        advertiseHostId: String,
        advertiseHostName: String,
        e2eeCredential: String?,
    ) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        projection = manager.getMediaProjection(resultCode, resultData)

        val metrics = resources.displayMetrics
        val width = metrics.widthPixels.coerceAtMost(maxWidth.coerceAtLeast(720))
        val height = metrics.heightPixels.coerceAtMost(maxHeight.coerceAtLeast(480))

        val certPath = resolveHostCertPath("host-cert.der")
        val advertise =
            if (mdnsAdvertise) {
                HostAdvertiseInfo(
                    hostId = advertiseHostId,
                    name = advertiseHostName,
                    port = 4433,
                    platform = "android",
                )
            } else {
                null
            }
        // Credential must be installed before startHost binds; the Rust-side
        // handshake then enforces it for every viewer (ECDHE-only when null).
        hostManager.start(bindAddr, certPath, fps, advertise, e2eeCredential)

        encoder =
            AndroidHardwareVideoEncoder
                .create(
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateKbps * 1000,
                    preferredCodec = VideoCodec.AV1,
                ).apply { start() }

        val thread = HandlerThread("LuminaHostCapture").apply { start() }
        captureThread = thread
        captureHandler = Handler(thread.looper)

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        imageReader?.setOnImageAvailableListener({ reader ->
            if (!shouldEmitFrame()) {
                reader.acquireLatestImage()?.close()
                return@setOnImageAvailableListener
            }
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val packets =
                    if (hostManager.isCurtainEnabled()) {
                        encoder?.encodeBlackFrame().orEmpty()
                    } else {
                        encoder?.encodeImage(image).orEmpty()
                    }
                packets.forEach { packet ->
                    hostManager.sendEncodedFrame(
                        width = packet.width.toInt(),
                        height = packet.height.toInt(),
                        timestampUs = packet.timestampUs.toLong(),
                        keyframe = packet.keyframe,
                        payload = packet.payload,
                    )
                }
                hostManager.refresh()
            } finally {
                image.close()
            }
        }, captureHandler)

        virtualDisplay =
            projection?.createVirtualDisplay(
                "LuminaHost",
                width,
                height,
                metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                captureHandler,
            )

        projection?.let { mediaProjection ->
            hostAudioCapture.start(mediaProjection) { pcm ->
                hostManager.sendHostAudio(pcm)
            }
        }
    }

    private fun stopStreaming() {
        hostAudioCapture.stop()
        // Quiesce the capture pipeline before releasing it: detach the surface
        // and listener first, then drain the capture HandlerThread so no
        // in-flight encode can touch the encoder/reader we release below
        // (MediaCodec is not thread-safe; a concurrent release during a
        // blocking dequeue crashes the process).
        virtualDisplay?.setSurface(null)
        imageReader?.setOnImageAvailableListener(null, null)
        val thread = captureThread
        if (thread != null) {
            thread.quitSafely()
            runCatching { thread.join(2_000) }
        }
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        encoder?.release()
        encoder = null
        projection?.stop()
        projection = null
        captureThread = null
        captureHandler = null
        hostManager.stop()
        streamConfigJob?.cancel()
        streamConfigJob = null
        lastFrames = 0L
        lastFpsSampleMs = 0L
        estimatedFps = 0
        nextFrameDeadlineNs = 0L
    }

    private fun openAppPendingIntent(): PendingIntent {
        val launchIntent =
            packageManager.getLaunchIntentForPackage(packageName)
                ?: Intent(Intent.ACTION_MAIN).setPackage(packageName)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        return PendingIntent.getActivity(this, 0, launchIntent, flags)
    }

    private fun stopPendingIntent(): PendingIntent {
        val stopIntent =
            Intent(this, AndroidHostService::class.java).apply {
                action = ACTION_STOP
            }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        return PendingIntent.getService(this, 1, stopIntent, flags)
    }

    private fun immutableFlag(): Int = PendingIntent.FLAG_IMMUTABLE

    /**
     * Host E2EE credential sourced from the app config: the relay device
     * password this device registered with (what relay viewers prove) or the
     * operator's shared connect password. Null => ECDHE-only sessions, which
     * is acceptable for attended direct/LAN hosting.
     */
    private fun hostCredentialFromConfig(): String? = runCatching {
        val config = runBlocking { getKoin().get<ConfigRepository>().getConfig() }
        config.viewer.relayConnectPassword?.takeIf { it.isNotBlank() }
            ?: config.connectivity.relayDevicePassword?.takeIf { it.isNotBlank() }
    }.getOrNull()

    companion object {
        const val ACTION_STOP = "com.luminaflex.host.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_BIND_ADDR = "bind_addr"
        const val EXTRA_FPS = "fps"
        const val EXTRA_MAX_WIDTH = "max_width"
        const val EXTRA_MAX_HEIGHT = "max_height"
        const val EXTRA_BITRATE_KBPS = "bitrate_kbps"
        const val EXTRA_LIVE_NOTIFICATION = "live_notification"
        const val EXTRA_MDNS_ADVERTISE = "mdns_advertise"
        const val EXTRA_ADVERTISE_HOST_ID = "advertise_host_id"
        const val EXTRA_ADVERTISE_HOST_NAME = "advertise_host_name"
        const val EXTRA_E2EE_CREDENTIAL = "e2ee_credential"
        private const val NOTIFICATION_ID = 42

        fun startIntent(
            context: Context,
            resultCode: Int,
            resultData: Intent,
            bindAddr: String = "0.0.0.0:4433",
            fps: Int = 60,
            maxWidth: Int = 1920,
            maxHeight: Int = 1080,
            bitrateKbps: Int = 12_000,
            liveNotification: Boolean = true,
            mdnsAdvertise: Boolean = true,
            advertiseHostId: String = "lumina-android",
            advertiseHostName: String = "Android device",
            e2eeCredential: String? = null,
        ): Intent = Intent(context, AndroidHostService::class.java).apply {
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_BIND_ADDR, bindAddr)
            putExtra(EXTRA_FPS, fps)
            putExtra(EXTRA_MAX_WIDTH, maxWidth)
            putExtra(EXTRA_MAX_HEIGHT, maxHeight)
            putExtra(EXTRA_BITRATE_KBPS, bitrateKbps)
            putExtra(EXTRA_LIVE_NOTIFICATION, liveNotification)
            putExtra(EXTRA_MDNS_ADVERTISE, mdnsAdvertise)
            putExtra(EXTRA_ADVERTISE_HOST_ID, advertiseHostId)
            putExtra(EXTRA_ADVERTISE_HOST_NAME, advertiseHostName)
            e2eeCredential?.takeIf { it.isNotBlank() }?.let { putExtra(EXTRA_E2EE_CREDENTIAL, it) }
        }

        fun stopIntent(context: Context): Intent = Intent(context, AndroidHostService::class.java).apply {
            action = ACTION_STOP
        }
    }
}
