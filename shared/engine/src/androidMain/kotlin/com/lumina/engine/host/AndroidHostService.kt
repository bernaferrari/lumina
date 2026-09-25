package com.lumina.engine.host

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
import android.util.Log
import android.widget.Toast
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.encode.AndroidHardwareVideoEncoder
import com.lumina.engine.platform.resolveHostCertPath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject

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

    /** Serializes session start/teardown so a restart can never race a draining stop. */
    private val sessionMutex = Mutex()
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
        if (intent?.action == ACTION_STOP) {
            // Drop foreground state and the service itself only after the
            // blocking teardown (capture thread join + host socket shutdown)
            // finished on IO — previously it ran synchronously on main and a
            // racing restart could hit a half-torn session.
            serviceScope.launch {
                withContext(Dispatchers.IO) { stopStreamingAndWait() }
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return START_NOT_STICKY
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
            } ?: run {
                // No consent token: nothing to stream, and no session to keep.
                stopSelf()
                return START_NOT_STICKY
            }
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
        // E2EE credential (relay device password / access code): the launcher
        // resolves it from config in its suspend start path and always sends
        // EXTRA_E2EE_CREDENTIAL. Blank/absent (stale restart intents, attended
        // direct hosting) degrades to ECDHE-only; the old runBlocking config
        // read blocked the main thread inside onStartCommand.
        val e2eeCredential =
            intent
                .getStringExtra(EXTRA_E2EE_CREDENTIAL)
                ?.takeIf { it.isNotBlank() }
                ?: "".also { Log.w(TAG, "E2EE credential absent from start intent; hosting ECDHE-only") }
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
        serviceScope.launch(Dispatchers.IO) {
            sessionMutex.withLock {
                // A re-delivered start intent while already streaming must
                // tear down the previous capture chain first, or its
                // ImageReader/encoder/HandlerThread leak (mirrors
                // AndroidHostAudioCapture.start's stop-first pattern). The
                // mutex also waits out any stop still draining, so the
                // restart can't race a running teardown.
                if (projection != null || hostManager.state.value.running) {
                    stopStreamingLocked()
                }
                startNotificationUpdates()
                startStreamConfigSync()
                runCatching {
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
                }.onFailure { failure -> abortStartup(failure) }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        streamConfigJob?.cancel()
        notificationJob?.cancel()
        // The scope dies right below, so a queued async teardown would never
        // run: finish it synchronously like before (bounded by the capture
        // thread join) before letting the process go away.
        runBlocking { stopStreamingAndWait() }
        serviceScope.cancel()
        notificationController.cancel(NOTIFICATION_ID)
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
        e2eeCredential: String,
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
        // handshake then enforces it for every viewer (ECDHE-only when empty).
        hostManager.start(bindAddr, certPath, fps, advertise, e2eeCredential)

        val thread = HandlerThread("LuminaHostCapture").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler

        encoder =
            AndroidHardwareVideoEncoder
                .create(
                    width = width,
                    height = height,
                    fps = fps,
                    bitrateBps = bitrateKbps * 1000,
                    preferredCodec = VideoCodec.AV1,
                ).apply {
                    start()
                    // MediaCodec is single-threaded: runtime bitrate updates
                    // from the config-sync loop ride this handler too.
                    attachControlHandler(handler)
                }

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

        // Audio is a degradation, not a failure: a projection that refuses
        // playback capture still streams video fine.
        runCatching {
            projection?.let { mediaProjection ->
                hostAudioCapture.start(mediaProjection) { pcm ->
                    hostManager.sendHostAudio(pcm)
                }
            }
        }.onFailure { failure ->
            Log.w(TAG, "Audio capture unavailable; continuing video-only", failure)
            serviceScope.launch {
                Toast.makeText(applicationContext, "Sharing without audio.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Start-path failure: tear down whatever partial state exists, then drop
     * the foreground notification and the service itself so sharing dies
     * cleanly instead of crashing the app or stranding a half session.
     * [HostSessionState] carries no error surface, so the user-visible reason
     * is a toast and the detail goes to the log. Runs under [sessionMutex].
     */
    private fun abortStartup(failure: Throwable) {
        Log.e(TAG, "Host start failed; stopping service", failure)
        stopStreamingLocked()
        serviceScope.launch {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
            stopSelf()
            Toast.makeText(applicationContext, "Screen sharing could not start.", Toast.LENGTH_LONG).show()
        }
    }

    /** Serialized teardown; callers run this off the main thread. */
    private suspend fun stopStreamingAndWait() = sessionMutex.withLock { stopStreamingLocked() }

    private fun stopStreamingLocked() {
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

    companion object {
        const val ACTION_STOP = "com.lumina.host.STOP"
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
        private const val TAG = "LuminaHostService"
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
            putExtra(EXTRA_E2EE_CREDENTIAL, e2eeCredential.orEmpty())
        }

        fun stopIntent(context: Context): Intent = Intent(context, AndroidHostService::class.java).apply {
            action = ACTION_STOP
        }
    }
}
