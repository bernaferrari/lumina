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

    /**
     * Serializes session start/teardown so a restart can never race a draining
     * stop, and lets onDestroy tear down without blocking the main thread.
     */
    private val lifecycle = HostSessionLifecycle(serviceScope, processTeardownScope)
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
    private var captureWidth = 0
    private var captureHeight = 0
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var densityDpi = 0
    private var actualCodec = VideoCodec.H264

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // Drop foreground state and the service itself only after the
            // blocking teardown (capture thread join + host socket shutdown)
            // finished on IO — previously it ran synchronously on main and a
            // racing restart could hit a half-torn session.
            serviceScope.launch {
                withContext(Dispatchers.IO) { lifecycle.serialized { stopStreamingLocked() } }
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
        lifecycle.launchStart {
            // A re-delivered start intent while already streaming must
            // tear down the previous capture chain first, or its
            // ImageReader/encoder/HandlerThread leak (mirrors
            // AndroidHostAudioCapture.start's stop-first pattern). The
            // lifecycle lock also waits out any stop still draining, so
            // the restart can't race a running teardown, and a destroyed
            // service never starts capture.
            if (projection != null || hostManager.state.value.running) {
                stopStreamingLocked()
            }
            startNotificationUpdates()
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
                )
                startStreamConfigSync()
            }.onFailure { failure -> abortStartup(failure) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        streamConfigJob?.cancel()
        notificationJob?.cancel()
        // Never wait on the main thread: startup can hold the session lock
        // across native start, and blocking here caused an ANR. Startup is
        // cancelled first; teardown (which also stops the MediaProjection)
        // runs on the process-lifetime scope as soon as the lock is free.
        lifecycle.destroy { stopStreamingLocked() }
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
                    val handler = captureHandler
                    handler?.post {
                        if (captureHandler !== handler || !hostManager.state.value.running) return@post
                        runCatching { applyCaptureProfile(config) }.onFailure(::endCaptureAfterFailure)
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
    ) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        projection = manager.getMediaProjection(resultCode, resultData)

        val metrics = resources.displayMetrics
        sourceWidth = metrics.widthPixels
        sourceHeight = metrics.heightPixels
        densityDpi = metrics.densityDpi
        val (width, height) = hostCaptureSize(sourceWidth, sourceHeight, maxWidth, maxHeight)
        captureWidth = width
        captureHeight = height
        AndroidRemoteInputInjector.setCaptureSize(width, height)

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

        val thread = HandlerThread("LuminaHostCapture").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)
        captureHandler = handler
        val capturedProjection = checkNotNull(projection)
        capturedProjection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    serviceScope.launch {
                        val stopped = withContext(Dispatchers.IO) {
                            lifecycle.serialized {
                                if (projection !== capturedProjection) {
                                    false
                                } else {
                                    stopStreamingLocked()
                                    true
                                }
                            }
                        }
                        if (stopped) {
                            stopForeground(Service.STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    }
                }
            },
            handler,
        )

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

        val activeEncoder = checkNotNull(encoder)
        actualCodec = activeEncoder.activeCodec
        hostManager.start(
            bindAddr,
            certPath,
            activeEncoder.activeCodec,
            HostStreamRuntimeConfig(width, height, bitrateKbps, fps),
            advertise,
        )

        imageReader = createCaptureReader(width, height, handler)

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

        // Audio is optional; a device that refuses playback capture can share video.
        runCatching {
            projection?.let { mediaProjection ->
                hostAudioCapture.start(mediaProjection) { pcm -> hostManager.sendHostAudio(pcm) }
            }
        }.onFailure { failure ->
            Log.w(TAG, "Audio capture unavailable; continuing video-only", failure)
            serviceScope.launch {
                Toast.makeText(applicationContext, "Sharing without audio.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun createCaptureReader(width: Int, height: Int, handler: Handler): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).also { reader ->
            reader.setOnImageAvailableListener({ activeReader ->
                if (imageReader !== activeReader) {
                    activeReader.acquireLatestImage()?.close()
                    return@setOnImageAvailableListener
                }
                try {
                    // Apply an authenticated profile before admitting its next encoded picture.
                    applyCaptureProfile(hostManager.streamConfig())
                } catch (failure: Exception) {
                    endCaptureAfterFailure(failure)
                    return@setOnImageAvailableListener
                }
                if (imageReader !== activeReader) return@setOnImageAvailableListener
                if (!shouldEmitFrame()) {
                    activeReader.acquireLatestImage()?.close()
                    return@setOnImageAvailableListener
                }
                val image = activeReader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (hostManager.takeKeyframeRequest()) {
                        check(encoder?.requestKeyframe() == true) { "The screen encoder couldn't recover its picture." }
                    }
                    val packets = encoder?.encodeImage(image).orEmpty()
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
                } catch (failure: Exception) {
                    endCaptureAfterFailure(failure)
                } finally {
                    image.close()
                }
            }, handler)
        }

    private fun endCaptureAfterFailure(failure: Throwable) {
        val failedProjection = projection
        Log.e(TAG, "Screen capture ended", failure)
        serviceScope.launch {
            val stopped = withContext(Dispatchers.IO) {
                lifecycle.serialized {
                    if (projection !== failedProjection) {
                        false
                    } else {
                        stopStreamingLocked()
                        true
                    }
                }
            }
            if (stopped) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
                stopSelf()
                Toast.makeText(applicationContext, "Screen sharing ended. Start sharing again.", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Runs on the same handler as encoding; existing projection consent stays valid. */
    private fun applyCaptureProfile(config: HostStreamRuntimeConfig) {
        val (width, height) = hostCaptureSize(sourceWidth, sourceHeight, config.maxWidth, config.maxHeight)
        lockedFps = config.maxFps.coerceIn(1, 120)
        frameIntervalNs = 1_000_000_000L / lockedFps
        if (width != captureWidth || height != captureHeight) {
            val display = checkNotNull(virtualDisplay)
            val handler = checkNotNull(captureHandler)
            val replacement = AndroidHardwareVideoEncoder.create(width, height, lockedFps, config.bitrateKbps * 1000, actualCodec)
            var replacementReader: ImageReader? = null
            try {
                replacement.start()
                check(replacement.activeCodec == actualCodec) { "The selected screen encoder is no longer available" }
                replacement.attachControlHandler(handler)
                replacementReader = createCaptureReader(width, height, handler)
                display.setSurface(null)
                imageReader?.setOnImageAvailableListener(null, null)
                imageReader?.close()
                encoder?.release()
                encoder = replacement
                imageReader = replacementReader
                captureWidth = width
                captureHeight = height
                AndroidRemoteInputInjector.setCaptureSize(width, height)
                nextFrameDeadlineNs = 0L
                display.resize(width, height, densityDpi)
                display.setSurface(replacementReader.surface)
            } catch (failure: Throwable) {
                if (encoder !== replacement) replacement.release()
                if (imageReader !== replacementReader) replacementReader?.close()
                throw failure
            }
        } else if (config.bitrateKbps != appliedBitrateKbps) {
            encoder?.updateBitrate(config.bitrateKbps * 1000)
        }
        appliedBitrateKbps = config.bitrateKbps
    }

    /**
     * Start-path failure: tear down whatever partial state exists, then drop
     * the foreground notification and the service itself so sharing dies
     * cleanly instead of crashing the app or stranding a half session.
     * [HostSessionState] carries no error surface, so the user-visible reason
     * is a toast and the detail goes to the log. Runs under the [lifecycle] lock.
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
        captureWidth = 0
        captureHeight = 0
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
        private const val TAG = "LuminaHostService"

        /**
         * Outlives a destroyed service so its final teardown (capture thread
         * join, host socket shutdown, MediaProjection stop) always completes.
         */
        private val processTeardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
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
        }

        fun stopIntent(context: Context): Intent = Intent(context, AndroidHostService::class.java).apply {
            action = ACTION_STOP
        }
    }
}
