package com.lumina.engine.host

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.AtomicFile
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.encode.AndroidHardwareVideoEncoder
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
    internal val hostManager: HostSessionManager by inject()

    internal var projection: MediaProjection? = null

    @Volatile internal var virtualDisplay: VirtualDisplay? = null
    internal var pendingCapturedExtent: Pair<Int, Int>? = null
    internal var imageReader: ImageReader? = null
    internal var encoder: AndroidHardwareVideoEncoder? = null
    internal val hostAudioCapture = AndroidHostAudioCapture()
    internal var captureThread: HandlerThread? = null
    internal var captureHandler: Handler? = null

    private lateinit var notificationController: HostNotificationController
    internal val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * Serializes session start/teardown so a restart can never race a draining
     * stop, and lets onDestroy tear down without blocking the main thread.
     */
    internal val lifecycle = HostSessionLifecycle(serviceScope, processTeardownScope, sessionLock = captureLifecycleLock)
    internal val starts = HostServiceStarts()
    internal val desiredStartId get() = starts.owner
    internal var notificationJob: Job? = null
    internal var streamConfigJob: Job? = null
    private var liveNotificationEnabled = true

    internal var lastFrames = 0L
    internal var lastFpsSampleMs = 0L
    internal var estimatedFps = 0
    internal var lockedFps = 60
    internal var frameIntervalNs = 16_666_666L
    internal var nextFrameDeadlineNs = 0L
    internal var appliedBitrateKbps = 12_000
    internal var captureWidth = 0
    internal var captureHeight = 0
    internal var sourceWidth = 0
    internal var sourceHeight = 0
    internal var densityDpi = 0
    internal var actualCodec = VideoCodec.H264

    @Volatile internal var requestedControl = false

    @Volatile internal var inputDisplay: DisplayExtent? = null
    internal var firstInputFrameAfterUs: Long? = null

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

    internal fun finishIfCurrent(startId: Int): Boolean {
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

    /** MediaProjection callbacks and encoder replacement run on one capture handler. */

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

    internal fun localHostId(): String {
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
        internal const val TAG = "LuminaHostService"

        /**
         * Outlives a destroyed service so its final teardown (capture thread
         * join, host socket shutdown, MediaProjection stop) always completes.
         */
        internal val processTeardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        internal val captureLifecycleLock = Mutex()

        // Accessed only under captureLifecycleLock so an earlier Service's
        // asynchronous onDestroy cannot stop a replacement's native listener.
        @Volatile internal var hostServiceOwner: AndroidHostService? = null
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
