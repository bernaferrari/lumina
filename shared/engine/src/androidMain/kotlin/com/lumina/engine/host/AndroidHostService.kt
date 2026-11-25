package com.lumina.engine.host

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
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
import android.util.AtomicFile
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.widget.Toast
import com.lumina.domain.coroutines.suspendRunCatching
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

class AndroidHostService :
    Service(),
    KoinComponent {
    private val hostManager: HostSessionManager by inject()

    private var projection: MediaProjection? = null

    @Volatile private var virtualDisplay: VirtualDisplay? = null
    private var pendingCapturedExtent: Pair<Int, Int>? = null
    private var imageReader: ImageReader? = null
    private var encoder: AndroidHardwareVideoEncoder? = null
    private val hostAudioCapture = AndroidHostAudioCapture()
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private lateinit var notificationController: HostNotificationController
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Serializes session start/teardown so a restart can never race a draining
     * stop, and lets onDestroy tear down without blocking the main thread.
     */
    private val lifecycle = HostSessionLifecycle(serviceScope, processTeardownScope, sessionLock = captureLifecycleLock)
    private val starts = HostServiceStarts()
    private val desiredStartId get() = starts.owner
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

    @Volatile private var requestedControl = false

    @Volatile private var inputDisplay: DisplayExtent? = null
    private var firstInputFrameAfterUs: Long? = null

    private data class DisplayExtent(val width: Int, val height: Int, val densityDpi: Int, val rotation: Int)

    override fun onCreate() {
        super.onCreate()
        notificationController = HostNotificationController(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        starts.delivered(startId)
        if (intent?.action == ACTION_STOP) {
            val notificationOwner = intent.getIntExtra(EXTRA_STOP_OWNER, desiredStartId)
            if (!starts.acceptStop(startId, notificationOwner)) return START_NOT_STICKY
            // Drop foreground state and the service itself only after the
            // blocking teardown (capture thread join + host socket shutdown)
            // finished on IO — previously it ran synchronously on main and a
            // racing restart could hit a half-torn session.
            serviceScope.launch {
                withContext(Dispatchers.IO) {
                    lifecycle.serialized { if (desiredStartId == startId) stopStreamingLocked() }
                }
                finishIfCurrent(startId)
            }
            return START_NOT_STICKY
        }

        // Sticky restart after process death: no consent token survives, and
        // Android 14+ requires fresh MediaProjection consent for the FGS type,
        // so a restart cannot resume streaming — just shut down cleanly.
        if (intent == null || intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) != Activity.RESULT_OK) {
            if (desiredStartId == 0) stopSelfResult(startId)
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
                if (desiredStartId == 0) stopSelfResult(startId)
                return START_NOT_STICKY
            }
        val bindAddr = intent.getStringExtra(EXTRA_BIND_ADDR) ?: "0.0.0.0:4433"
        val fps = intent.getIntExtra(EXTRA_FPS, 60)
        val maxWidth = intent.getIntExtra(EXTRA_MAX_WIDTH, 1920)
        val maxHeight = intent.getIntExtra(EXTRA_MAX_HEIGHT, 1080)
        val bitrateKbps = intent.getIntExtra(EXTRA_BITRATE_KBPS, 12_000)
        val liveNotification = intent.getBooleanExtra(EXTRA_LIVE_NOTIFICATION, true)
        val audioSharing = when {
            !intent.getBooleanExtra(EXTRA_SHARE_AUDIO, false) -> HostAudioSharing.Off
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> HostAudioSharing.Unavailable
            else -> HostAudioSharing.Starting
        }
        val allowControl = intent.getBooleanExtra(EXTRA_ALLOW_CONTROL, false)
        val mdnsAdvertise = intent.getBooleanExtra(EXTRA_MDNS_ADVERTISE, true)
        val advertiseHostName =
            intent
                .getStringExtra(EXTRA_ADVERTISE_HOST_NAME)
                .orEmpty()
                .ifBlank { "Android device" }

        starts.accept(startId)
        val initialState =
            HostSessionState(
                running = true,
                audioSharing = audioSharing,
                bindAddress = bindAddr,
                startedAtEpochMs = System.currentTimeMillis(),
            )
        startForeground(
            NOTIFICATION_ID,
            notificationController.build(
                state = initialState,
                liveUpdates = liveNotification,
                estimatedFps = 0,
                openAppIntent = openAppPendingIntent(),
                stopIntent = stopPendingIntent(startId),
            ),
        )
        lifecycle.launchStart {
            if (desiredStartId != startId) return@launchStart
            // A re-delivered start intent while already streaming must
            // tear down the previous capture chain first, or its
            // ImageReader/encoder/HandlerThread leak (mirrors
            // AndroidHostAudioCapture.start's stop-first pattern). The
            // lifecycle lock also waits out any stop still draining, so
            // the restart can't race a running teardown, and a destroyed
            // service never starts capture.
            hostServiceOwner?.stopStreamingLocked()
            if (desiredStartId != startId) return@launchStart
            liveNotificationEnabled = liveNotification
            lockedFps = fps.coerceIn(1, 120)
            frameIntervalNs = 1_000_000_000L / lockedFps
            appliedBitrateKbps = bitrateKbps
            hostServiceOwner = this
            startNotificationUpdates(startId)
            suspendRunCatching {
                startProjection(
                    startId = startId,
                    resultCode = Activity.RESULT_OK,
                    resultData = resultData,
                    bindAddr = bindAddr,
                    fps = fps,
                    maxWidth = maxWidth,
                    maxHeight = maxHeight,
                    bitrateKbps = bitrateKbps,
                    audioSharing = audioSharing,
                    allowControl = allowControl,
                    mdnsAdvertise = mdnsAdvertise,
                    advertiseHostName = advertiseHostName,
                )
                startStreamConfigSync(startId)
            }.onFailure { failure -> abortStartup(startId, failure) }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (hostServiceOwner !== this) return
        val capturesOnlyFullDisplay = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        if (!requestedControl && !capturesOnlyFullDisplay) return
        if (defaultDisplayExtent() == inputDisplay) return
        AndroidRemoteInputInjector.updateCaptureGeometry(null)
        val handler = captureHandler ?: return
        val startId = desiredStartId
        handler.post {
            if (desiredStartId != startId || captureHandler !== handler || hostServiceOwner !== this) return@post
            val display = defaultDisplayExtent()
            if (display != null && display == inputDisplay) {
                // A resize callback already validated this display. Recover from the
                // main-thread invalidation with a fresh picture of that same display.
                invalidateInputGeometry()
                encoder?.requestKeyframe()
                return@post
            }
            inputDisplay = null
            invalidateInputGeometry()
            if (capturesOnlyFullDisplay && display != null) {
                refreshCapturedGeometry(display.width, display.height, startId)
            }
        }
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

    private fun finishIfCurrent(startId: Int): Boolean {
        if (!starts.finishIfCurrent(startId, ::stopSelfResult)) return false
        stopForeground(Service.STOP_FOREGROUND_REMOVE)
        return true
    }

    private fun startNotificationUpdates(startId: Int) {
        notificationJob?.cancel()
        notificationJob =
            serviceScope.launch {
                while (isActive && desiredStartId == startId) {
                    val state = hostManager.state.value
                    if (state.running) {
                        updateEstimatedFps(state)
                        val notification =
                            notificationController.build(
                                state = state,
                                liveUpdates = liveNotificationEnabled,
                                estimatedFps = estimatedFps,
                                openAppIntent = openAppPendingIntent(),
                                stopIntent = stopPendingIntent(startId),
                            )
                        notificationController.update(NOTIFICATION_ID, notification)
                    }
                    delay(if (liveNotificationEnabled) 1_000 else 5_000)
                }
            }
    }

    private fun startStreamConfigSync(startId: Int) {
        streamConfigJob?.cancel()
        streamConfigJob =
            serviceScope.launch {
                while (isActive) {
                    val config = hostManager.streamConfig()
                    val handler = captureHandler
                    handler?.post {
                        if (captureHandler !== handler || !hostManager.state.value.running) return@post
                        runCatching { applyCaptureProfile(config, startId) }.onFailure { endCaptureAfterFailure(startId, it) }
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
        startId: Int,
        resultCode: Int,
        resultData: Intent,
        bindAddr: String,
        fps: Int,
        maxWidth: Int,
        maxHeight: Int,
        bitrateKbps: Int,
        audioSharing: HostAudioSharing,
        allowControl: Boolean,
        mdnsAdvertise: Boolean,
        advertiseHostName: String,
    ) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        projection = manager.getMediaProjection(resultCode, resultData)

        val display = defaultDisplayExtent()
        val fallback = resources.displayMetrics
        sourceWidth = display?.width ?: fallback.widthPixels
        sourceHeight = display?.height ?: fallback.heightPixels
        densityDpi = display?.densityDpi ?: fallback.densityDpi
        requestedControl = allowControl
        inputDisplay = display.takeIf { allowControl && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE }
        invalidateInputGeometry()
        val limits = HostStreamRuntimeConfig(maxWidth, maxHeight, bitrateKbps, fps)
        val (width, height) = hostCaptureSize(sourceWidth, sourceHeight, maxWidth, maxHeight)
        captureWidth = width
        captureHeight = height

        val certPath = resolveHostCertPath("host-cert.der")
        val advertise =
            if (mdnsAdvertise) {
                HostAdvertiseInfo(
                    hostId = localHostId(),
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
                override fun onCapturedContentResize(width: Int, height: Int) {
                    if (desiredStartId == startId && projection === capturedProjection && hostServiceOwner === this@AndroidHostService) {
                        refreshCapturedGeometry(width, height, startId)
                    }
                }

                override fun onStop() {
                    serviceScope.launch {
                        val stopped = withContext(Dispatchers.IO) {
                            lifecycle.serialized {
                                if (desiredStartId != startId || projection !== capturedProjection) {
                                    false
                                } else {
                                    stopStreamingLocked()
                                    true
                                }
                            }
                        }
                        if (stopped) {
                            finishIfCurrent(startId)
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
            limits,
            advertise,
            audioSharing,
        )

        imageReader = createCaptureReader(width, height, handler, startId)

        virtualDisplay =
            projection?.createVirtualDisplay(
                "LuminaHost",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                captureHandler,
            )

        handler.post {
            if (desiredStartId == startId && projection === capturedProjection && hostServiceOwner === this) {
                pendingCapturedExtent?.let { (width, height) ->
                    pendingCapturedExtent = null
                    refreshCapturedGeometry(width, height, startId)
                }
            }
        }

        if (audioSharing == HostAudioSharing.Starting) {
            runCatching {
                hostAudioCapture.start(
                    projection = capturedProjection,
                    onPcm = { pcm ->
                        if (desiredStartId == startId) hostManager.sendHostAudio(pcm)
                    },
                    onFailure = {
                        serviceScope.launch {
                            if (desiredStartId == startId) hostManager.updateAudioSharing(HostAudioSharing.Unavailable)
                        }
                    },
                )
                hostManager.updateAudioSharing(HostAudioSharing.Active)
            }.onFailure { failure ->
                Log.w(TAG, "Device audio capture unavailable", failure)
                hostManager.updateAudioSharing(HostAudioSharing.Unavailable)
            }
        }
    }

    @Suppress("DEPRECATION") // Real display metrics exclude the hosting app's window bounds.
    private fun defaultDisplayExtent(): DisplayExtent? {
        val manager = getSystemService(DisplayManager::class.java)
        val display = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
        val metrics = DisplayMetrics()
        display.getRealMetrics(metrics)
        if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return null
        return DisplayExtent(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi, display.rotation)
    }

    /** MediaProjection callbacks and encoder replacement run on one capture handler. */
    private fun refreshCapturedGeometry(width: Int, height: Int, startId: Int) {
        if (width <= 0 || height <= 0) return
        if (virtualDisplay == null) {
            pendingCapturedExtent = width to height
            return
        }
        val display = defaultDisplayExtent()
        val controlDisplay = display?.takeIf { requestedControl && it.width == width && it.height == height }
        val nextDensity = display?.densityDpi ?: densityDpi
        if (width == sourceWidth && height == sourceHeight && nextDensity == densityDpi && inputDisplay == controlDisplay) return
        inputDisplay = controlDisplay
        invalidateInputGeometry()
        sourceWidth = width
        sourceHeight = height
        densityDpi = nextDensity
        try {
            applyCaptureProfile(hostManager.streamConfig(), startId)
            if (controlDisplay != null) encoder?.requestKeyframe()
        } catch (failure: Exception) {
            endCaptureAfterFailure(startId, failure)
        }
    }

    private fun invalidateInputGeometry() {
        AndroidRemoteInputInjector.updateCaptureGeometry(null)
        firstInputFrameAfterUs = if (inputDisplay != null) SystemClock.elapsedRealtimeNanos() / 1_000 else null
    }

    private fun publishInputGeometry(width: Int, height: Int, timestampUs: Long, startId: Int) {
        val earliest = firstInputFrameAfterUs ?: return
        val display = inputDisplay ?: return
        if (timestampUs < earliest || desiredStartId != startId || hostServiceOwner !== this) return
        if (!hostManager.state.value.viewerConnected || width != captureWidth || height != captureHeight) return
        AndroidRemoteInputInjector.updateCaptureGeometry(
            HostCaptureInputGeometry(width, height, display.width, display.height, timestampUs),
        )
        firstInputFrameAfterUs = null
    }

    private fun createCaptureReader(width: Int, height: Int, handler: Handler, startId: Int): ImageReader =
        ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).also { reader ->
            reader.setOnImageAvailableListener({ activeReader ->
                if (desiredStartId != startId || hostServiceOwner !== this || imageReader !== activeReader) {
                    activeReader.acquireLatestImage()?.close()
                    return@setOnImageAvailableListener
                }
                try {
                    // Apply an authenticated profile before admitting its next encoded picture.
                    applyCaptureProfile(hostManager.streamConfig(), startId)
                } catch (failure: Exception) {
                    endCaptureAfterFailure(startId, failure)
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
                        if (packet.keyframe) {
                            publishInputGeometry(packet.width.toInt(), packet.height.toInt(), packet.timestampUs.toLong(), startId)
                        }
                    }
                    hostManager.refresh()
                } catch (failure: Exception) {
                    endCaptureAfterFailure(startId, failure)
                } finally {
                    image.close()
                }
            }, handler)
        }

    private fun endCaptureAfterFailure(startId: Int, failure: Throwable) {
        val failedProjection = projection
        Log.e(TAG, "Screen capture ended", failure)
        serviceScope.launch {
            val stopped = withContext(Dispatchers.IO) {
                lifecycle.serialized {
                    if (desiredStartId != startId || projection !== failedProjection) {
                        false
                    } else {
                        stopStreamingLocked()
                        true
                    }
                }
            }
            if (stopped && finishIfCurrent(startId)) {
                Toast.makeText(applicationContext, "Screen sharing ended. Start sharing again.", Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Runs on the same handler as encoding; existing projection consent stays valid. */
    private fun applyCaptureProfile(config: HostStreamRuntimeConfig, startId: Int) {
        val (width, height) = hostCaptureSize(sourceWidth, sourceHeight, config.maxWidth, config.maxHeight)
        lockedFps = config.maxFps.coerceIn(1, 120)
        frameIntervalNs = 1_000_000_000L / lockedFps
        if (width != captureWidth || height != captureHeight) {
            invalidateInputGeometry()
            val display = checkNotNull(virtualDisplay)
            val handler = checkNotNull(captureHandler)
            val replacement = AndroidHardwareVideoEncoder.create(width, height, lockedFps, config.bitrateKbps * 1000, actualCodec)
            var replacementReader: ImageReader? = null
            try {
                replacement.start()
                check(replacement.activeCodec == actualCodec) { "The selected screen encoder is no longer available" }
                replacement.attachControlHandler(handler)
                replacementReader = createCaptureReader(width, height, handler, startId)
                display.setSurface(null)
                imageReader?.setOnImageAvailableListener(null, null)
                imageReader?.close()
                encoder?.release()
                encoder = replacement
                imageReader = replacementReader
                captureWidth = width
                captureHeight = height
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
    private fun abortStartup(startId: Int, failure: Throwable) {
        Log.e(TAG, "Host start failed; stopping service", failure)
        stopStreamingLocked()
        serviceScope.launch {
            if (finishIfCurrent(startId)) {
                Toast.makeText(applicationContext, "Screen sharing could not start.", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun stopStreamingLocked() {
        if (hostServiceOwner === this) AndroidRemoteInputInjector.updateCaptureGeometry(null)
        requestedControl = false
        inputDisplay = null
        firstInputFrameAfterUs = null
        notificationJob?.cancel()
        notificationJob = null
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
        pendingCapturedExtent = null
        if (hostServiceOwner === this) {
            hostManager.stop()
            hostServiceOwner = null
        }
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

    private fun stopPendingIntent(startId: Int): PendingIntent {
        val stopIntent =
            Intent(this, AndroidHostService::class.java).apply {
                action = ACTION_STOP
                putExtra(EXTRA_STOP_OWNER, startId)
            }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        return PendingIntent.getService(this, startId, stopIntent, flags)
    }

    private fun localHostId(): String {
        val identity = AtomicFile(File(noBackupFilesDir, "nearby-host-id"))
        try {
            return UUID.fromString(identity.readFully().decodeToString()).toString()
        } catch (_: FileNotFoundException) {
            // A new installation needs its own identity, independent of relay enrollment.
        }
        val id = UUID.randomUUID().toString()
        val output = identity.startWrite()
        try {
            output.write(id.encodeToByteArray())
            identity.finishWrite(output)
        } catch (error: Exception) {
            identity.failWrite(output)
            throw error
        }
        return id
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
        private const val EXTRA_SHARE_AUDIO = "share_audio"
        private const val EXTRA_ALLOW_CONTROL = "allow_control"
        const val EXTRA_MDNS_ADVERTISE = "mdns_advertise"
        private const val EXTRA_STOP_OWNER = "stop_owner"
        const val EXTRA_ADVERTISE_HOST_NAME = "advertise_host_name"
        private const val TAG = "LuminaHostService"

        /**
         * Outlives a destroyed service so its final teardown (capture thread
         * join, host socket shutdown, MediaProjection stop) always completes.
         */
        private val processTeardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val captureLifecycleLock = Mutex()

        // Accessed only under captureLifecycleLock so an earlier Service's
        // asynchronous onDestroy cannot stop a replacement's native listener.
        @Volatile private var hostServiceOwner: AndroidHostService? = null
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
            advertiseHostName: String = "Android device",
            shareAudio: Boolean = false,
            allowControl: Boolean = false,
        ): Intent = Intent(context, AndroidHostService::class.java).apply {
            putExtra(EXTRA_RESULT_CODE, resultCode)
            putExtra(EXTRA_RESULT_DATA, resultData)
            putExtra(EXTRA_BIND_ADDR, bindAddr)
            putExtra(EXTRA_FPS, fps)
            putExtra(EXTRA_MAX_WIDTH, maxWidth)
            putExtra(EXTRA_MAX_HEIGHT, maxHeight)
            putExtra(EXTRA_BITRATE_KBPS, bitrateKbps)
            putExtra(EXTRA_LIVE_NOTIFICATION, liveNotification)
            putExtra(EXTRA_SHARE_AUDIO, shareAudio)
            putExtra(EXTRA_ALLOW_CONTROL, allowControl)
            putExtra(EXTRA_MDNS_ADVERTISE, mdnsAdvertise)
            putExtra(EXTRA_ADVERTISE_HOST_NAME, advertiseHostName)
        }

        fun stopIntent(context: Context): Intent = Intent(context, AndroidHostService::class.java).apply {
            action = ACTION_STOP
        }
    }
}
