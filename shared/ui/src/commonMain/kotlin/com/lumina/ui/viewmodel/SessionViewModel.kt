package com.lumina.ui.viewmodel

import com.lumina.engine.access.pairingLink
import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.rdp.isRdpSession
import com.lumina.connectivity.resolver.RouteResolutionException
import com.lumina.connectivity.vnc.isMacOsVncTarget
import com.lumina.connectivity.vnc.isVncSession
import com.lumina.domain.model.Capability
import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.StreamQualityProfile
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.StreamingSettings
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.model.VncAuthMode
import com.lumina.domain.model.companionDeckLayout
import com.lumina.domain.model.moveCompanionFavorite
import com.lumina.domain.model.setCompanionDeckLayout
import com.lumina.domain.model.toggleCompanionFavorite
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsInput
import com.lumina.engine.platform.resolveHostCertPath
import com.lumina.engine.platform.stageRelayHostCert
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionStaleDestinationException
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.quality.AdaptiveQualityController
import com.lumina.engine.quality.AdaptiveQualityLevel
import com.lumina.engine.quality.QualityPreset
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.eventlog.InteractionLogger
import com.lumina.plugins.SessionPluginCoordinator
import com.lumina.ui.components.RemoteSpecialKey
import com.lumina.ui.components.RemoteTextDeliveryMode
import com.lumina.ui.components.session.streamTextSubmission
import com.lumina.ui.platform.isSessionRecordingExportSupported
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.preview.HostPreviewStore
import com.lumina.ui.viewmodel.session.AutoReconnectDecision
import com.lumina.ui.viewmodel.session.COMPANION_RETRY_ROUTE_UNAVAILABLE_REASON
import com.lumina.ui.viewmodel.session.CertTrustDecision
import com.lumina.ui.viewmodel.session.CompanionActionFeedback
import com.lumina.ui.viewmodel.session.CompanionRequestGate
import com.lumina.ui.viewmodel.session.DESKTOP_COMPOSER_TARGET
import com.lumina.ui.viewmodel.session.LiteralInputDispatch
import com.lumina.ui.viewmodel.session.LiteralInputReferenceSize
import com.lumina.ui.viewmodel.session.SessionChatController
import com.lumina.ui.viewmodel.session.SessionConnectCoordinator
import com.lumina.ui.viewmodel.session.SessionDisplayController
import com.lumina.ui.viewmodel.session.SessionFeatureController
import com.lumina.ui.viewmodel.session.SessionFinderController
import com.lumina.ui.viewmodel.session.SessionInputActions
import com.lumina.ui.viewmodel.session.SessionLaunchCredential
import com.lumina.ui.viewmodel.session.SessionLifecyclePolicy
import com.lumina.ui.viewmodel.session.SessionLiteralInputDispatcher
import com.lumina.ui.viewmodel.session.SessionMediaServices
import com.lumina.ui.viewmodel.session.SessionRemoteIo
import com.lumina.ui.viewmodel.session.SessionStreamConfig
import com.lumina.ui.viewmodel.session.SessionStreamConfigDelivery
import com.lumina.ui.viewmodel.session.SessionTextDeliveryState
import com.lumina.ui.viewmodel.session.SessionTextRoute
import com.lumina.ui.viewmodel.session.SessionTextSubmission
import com.lumina.ui.viewmodel.session.SessionTunnelController
import com.lumina.ui.viewmodel.session.SessionViewportController
import com.lumina.ui.viewmodel.session.SunshineLiteralRoute
import com.lumina.ui.viewmodel.session.SunshineSessionOrchestrator
import com.lumina.ui.viewmodel.session.TextSubmissionReservation
import com.lumina.ui.viewmodel.session.VIDEO_HEALTH_WATCH_TICK_MS
import com.lumina.ui.viewmodel.session.VideoHealth
import com.lumina.ui.viewmodel.session.acknowledgeTextSubmission
import com.lumina.ui.viewmodel.session.companionActionFailure
import com.lumina.ui.viewmodel.session.companionActionFeedback
import com.lumina.ui.viewmodel.session.companionTextLimitReason
import com.lumina.ui.viewmodel.session.dismissTextSubmission
import com.lumina.ui.viewmodel.session.failTextSubmission
import com.lumina.ui.viewmodel.session.isStaleDesktop
import com.lumina.ui.viewmodel.session.isTransientPointerSample
import com.lumina.ui.viewmodel.session.literalInputReferenceSize
import com.lumina.ui.viewmodel.session.literalTextLimitReason
import com.lumina.ui.viewmodel.session.markTextSentUnacknowledged
import com.lumina.ui.viewmodel.session.mergedVideoHealth
import com.lumina.ui.viewmodel.session.recordInterruption
import com.lumina.ui.viewmodel.session.reserveTextSubmission
import com.lumina.ui.viewmodel.session.settleReservedTextSubmission
import com.lumina.ui.viewmodel.session.staleDestinationReason
import com.lumina.ui.viewmodel.session.sunshineAddressOf
import com.lumina.ui.viewmodel.session.sunshineHostId
import com.lumina.ui.viewmodel.session.sunshineVideoHealth
import com.lumina.ui.viewmodel.session.validUndo
import com.lumina.ui.viewmodel.session.videoHealthDecision
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.annotation.Factory
import org.koin.core.annotation.Named
import org.orbitmvi.orbit.OrbitContainer
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/** A reserved text record settled because the session changed under it: keep the text, name the uncertainty. */
private const val SESSION_CHANGED_BEFORE_SEND_REASON =
    "The connection changed while this text was sending - check the computer and send it again if needed."
private const val SESSION_CHANGED_DURING_SEND_REASON =
    "The connection changed while this text was being delivered - it may have applied. Check the computer before sending it again."

@Factory
class SessionViewModel(
    private val sessionConnect: SessionConnectCoordinator,
    private val sessionMedia: SessionMediaServices,
    private val sessionInput: SessionInputActions,
    private val sessionRemoteIo: SessionRemoteIo,
    private val connectivity: ConnectivityManager,
    private val engineFactory: ProtocolEngineFactory,
    private val pluginCoordinator: SessionPluginCoordinator,
    private val configRepository: ConfigRepository,
    private val hostPreviewStore: HostPreviewStore,
    private val interactionLogger: InteractionLogger,
    private val rustBridge: RustEngineBridge,
    private val credentialVault: CredentialVault,
    @Named("main") parentScope: CoroutineScope,
    private val receivedFilesHistory: com.lumina.ui.platform.ReceivedFilesHistory,
) : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
    private val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)

    /**
     * Native teardown lane on Default. [close] cancels [lifecycleJob] once the
     * engine snapshot is captured but before engine/media teardown runs, so that
     * blocking work must live outside the cancelled tree.
     */
    private val teardownScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Default)
    override val container: OrbitContainer<SessionUiState, SessionUiState, SessionSideEffect> =
        scope.orbitContainer(SessionUiState())

    /**
     * High-frequency frame side-channel. Decoded video frames (up to 60fps) bypass
     * the Orbit intent queue and [SessionUiState] entirely and are emitted here, so a
     * new frame never recomposes the toolbar/status/input handlers — only
     * `RemoteDesktopCanvas` observes this flow. Keeping frames off the Orbit queue
     * also stops frame decoding from contending with input intents, which are
     * serialized through that queue.
     */
    private val frameSink = MutableStateFlow<VideoFrame?>(null)
    private val framePublication = SessionFramePublication()
    private val remoteCursorSink = MutableStateFlow<com.lumina.engine.protocol.RemoteCursor?>(null)
    val remoteCursorFlow = remoteCursorSink.asStateFlow()

    val frameFlow: StateFlow<VideoFrame?> = frameSink.asStateFlow()

    /**
     * High-frequency collaborator-cursor side-channel, mirroring [frameFlow].
     * Cursor moves arrive at pointer frequency; routing them through the Orbit
     * intent queue recomposed the whole session screen for a paint that only
     * [com.lumina.ui.components.session.RemoteDesktopCanvas] performs. The canvas
     * reads this flow inside its draw phase, so a cursor update invalidates the
     * draw scope alone. [SessionUiState.collaboratorCursors] has no other reader
     * and is intentionally left at its default.
     */
    private val collaboratorCursorSink = MutableStateFlow<List<CollaboratorCursor>>(emptyList())
    val collaboratorCursorFlow: StateFlow<List<CollaboratorCursor>> = collaboratorCursorSink.asStateFlow()

    /** Cursor bookkeeping shared by the engine's cursor and participant collectors. */
    private val collaboratorCursorLock = Mutex()
    private val collaboratorCursorsById = HashMap<String, CollaboratorCursor>()

    /**
     * Metrics side-channel. Every metrics tick lands here without an Orbit
     * reduce; [SessionUiState.metrics] is mirrored only when a value its
     * consumers render actually changes (see [metricsRenderKey]).
     */
    private val metricsSink = MutableStateFlow(StreamMetrics())
    val metricsFlow: StateFlow<StreamMetrics> = metricsSink.asStateFlow()

    /** Last metrics projection already mirrored into [SessionUiState.metrics]. */
    @Volatile
    private var lastMetricsRenderKey: MetricsRenderKey? = null

    /**
     * Projection of [StreamMetrics] at the precision its [SessionUiState]
     * consumers render: the developer metrics panel shows Int-rounded
     * latency/fps/bitrate and the delivered/decoded/presented/frame-age lines,
     * and session diagnostics buckets frame age by whole milliseconds.
     * Sub-integer churn below those precisions re-renders nothing, so it must
     * not run the Orbit reduce pipeline either.
     */
    private data class MetricsRenderKey(
        val latencyMs: Int,
        val fps: Int,
        val bitrateKbps: Int,
        val deliveredFps: Int,
        val decodedFps: Int,
        val presentedFps: Int,
        val frameAgeMs: Int,
    )

    private fun metricsRenderKey(metrics: StreamMetrics) = MetricsRenderKey(
        latencyMs = metrics.latencyMs.roundToInt(),
        fps = metrics.fps.roundToInt(),
        bitrateKbps = metrics.bitrateKbps.roundToInt(),
        deliveredFps = metrics.deliveredFps.roundToInt(),
        decodedFps = metrics.decodedFps.roundToInt(),
        presentedFps = metrics.presentedFps.roundToInt(),
        frameAgeMs = metrics.frameAgeMs.roundToInt(),
    )

    private suspend fun publishCollaboratorCursor(cursor: CollaboratorCursor) {
        val snapshot = collaboratorCursorLock.withLock {
            if (cursor.active) {
                collaboratorCursorsById[cursor.participantId] = cursor
            } else {
                collaboratorCursorsById.remove(cursor.participantId)
            }
            collaboratorCursorsById.values.toList()
        }
        collaboratorCursorSink.value = snapshot
    }

    private suspend fun clearCollaboratorCursors() {
        collaboratorCursorLock.withLock { collaboratorCursorsById.clear() }
        collaboratorCursorSink.value = emptyList()
    }

    /** Last viewport presets/preset delivered with a frame, used to skip no-op reduces. */
    @Volatile
    private var lastFramePresets: List<ViewportPreset>? = null

    @Volatile
    private var lastFrameViewport: ViewportPreset? = null

    /**
     * Live video-health side-channel, mirroring [frameFlow]: health flips are
     * low-frequency but must never queue behind Orbit intents, and the chrome
     * that renders them must not wait on a [SessionUiState] reduce. Carries
     * the merged state of every wanted video path (native stream, enabled
     * live Sunshine stream) per
     * [com.lumina.ui.viewmodel.session.videoHealthDecision]; only
     * [VideoHealth.Interrupted] renders a card ("Video interrupted" +
     * Retry). [VideoHealth.Unavailable] defers to the existing honest
     * connection/video-off/FAILED states, and
     * [VideoHealth.IdleButHealthy] renders nothing — an unchanged desktop
     * is normal, not an alarm.
     */
    private val videoHealthSink = MutableStateFlow(VideoHealth.Unavailable)
    val videoHealth: StateFlow<VideoHealth> = videoHealthSink.asStateFlow()

    /** Last decoded-frame arrival on the NATIVE path, monotonic ms; written from engine-observer threads. */
    @Volatile
    private var lastNativeFrameAtMs = 0L

    /**
     * Last host idle-healthy heartbeat receipt, monotonic ms — stamped per
     * EVENT by the idle-observation collector in [engineObserver]:
     * consecutive heartbeats on a static desktop are IDENTICAL metrics
     * values that the metrics StateFlow suppresses, so the engine records
     * each heartbeat on a dedicated never-conflated flow and only that
     * path refreshes this clock.
     */
    @Volatile
    private var lastCaptureIdleHealthyAtMs = 0L

    /** Native-path start (grace origin), monotonic ms; 0 while no path is armed. */
    @Volatile
    private var nativePathStartedAtMs = 0L

    /** Last Sunshine decoded-frames bump, monotonic ms — Sunshine's own signal only. */
    @Volatile
    private var lastSunshineFrameAtMs = 0L

    /** Sunshine-path start (grace origin), re-armed on every phase transition. */
    @Volatile
    private var sunshinePathStartedAtMs = 0L

    /**
     * Monotonic clock for the health watcher, one origin for the VM's lifetime.
     * A var so tests can drive it; production never replaces it.
     */
    private val videoHealthClockOrigin = TimeSource.Monotonic.markNow()
    internal var videoStallNowMs: () -> Long = { videoHealthClockOrigin.elapsedNow().inWholeMilliseconds }

    /**
     * Engine session generation and selected display the armed native path
     * last based its evidence on. When either changes, the previous
     * session/display's frames and idle heartbeats say nothing about the
     * picture now being watched, so the observations void and the Starting
     * grace re-arms. Written only by the watcher coroutine.
     */
    private var watchEngineGeneration = -1L
    private var watchDisplayIndex = -1

    /**
     * Clears the native-path clocks and resets the side-channel. Used
     * wherever a native video path (re)starts ([armNow] = true — arms the
     * Starting grace) and wherever the session tears a path down, so a
     * stale state never outlives its stream.
     */
    private fun resetVideoStallWatch(armNow: Boolean) {
        nativePathStartedAtMs = if (armNow) videoStallNowMs() else 0L
        lastNativeFrameAtMs = 0L
        lastCaptureIdleHealthyAtMs = 0L
        videoHealthSink.value = if (armNow) VideoHealth.Starting else VideoHealth.Unavailable
    }

    /**
     * Watcher-tick guard for requirement "observations reset when the
     * session or display generation changes": while a native path is armed,
     * a moved engine session token (a replaced session under the same
     * engine) or a changed display selection voids the old path's frame and
     * idle-healthy evidence and re-arms the Starting grace — an old
     * session's heartbeats must not refresh a replacement session's
     * health. The first tick after an arm merely learns the baseline; a
     * disarmed watch forgets it.
     */
    private fun maybeVoidNativeObservationsForGenerationChange(state: SessionUiState, currentEngine: ProtocolEngine?) {
        if (nativePathStartedAtMs <= 0L) {
            watchEngineGeneration = -1L
            watchDisplayIndex = -1
            return
        }
        val engineGeneration = currentEngine?.sessionGeneration ?: -1L
        val displayIndex = state.selectedDisplayIndex
        if (watchEngineGeneration == -1L || watchDisplayIndex == -1) {
            watchEngineGeneration = engineGeneration
            watchDisplayIndex = displayIndex
            return
        }
        if (engineGeneration != watchEngineGeneration || displayIndex != watchDisplayIndex) {
            watchEngineGeneration = engineGeneration
            watchDisplayIndex = displayIndex
            nativePathStartedAtMs = videoStallNowMs()
            lastNativeFrameAtMs = 0L
            lastCaptureIdleHealthyAtMs = 0L
            videoHealthSink.value = VideoHealth.Starting
        }
    }

    init {
        scope.launch {
            configRepository.observeConfig().collectLatest { config ->
                intent {
                    reduce {
                        // Content consent (N06) is per-computer: re-derive it for the
                        // current host, and clear bodies already in state the moment
                        // consent goes away — the config flip and the session's own
                        // toggle both land here.
                        val contentEnabled = config.viewer.notificationContentHosts.contains(state.hostId)
                        state.copy(
                            smoothScaling = config.viewer.smoothScaling,
                            companionFavorites = config.viewer.companionFavorites[state.hostId].orEmpty(),
                            companionDeckLayout = config.viewer.companionDeckLayout(state.hostId),
                            notificationContentEnabled = contentEnabled,
                            companionSnapshot = if (contentEnabled) {
                                state.companionSnapshot
                            } else {
                                state.companionSnapshot?.withoutNotificationContent()
                            },
                        )
                    }
                }
            }
        }
    }

    // Connection bookkeeping. All writes happen inside Orbit intents, which the
    // event loop serializes on Dispatchers.Default — the single-writer rule below
    // relies on that confinement. close() is the one out-of-intent entry point;
    // its cleanup work is funneled through an intent first (see [close]).
    // Volatile: the idle-heartbeat collector also reads it from Default
    // threads to gate stale-generation stamps.
    @Volatile
    private var engine: ProtocolEngine? = null

    internal val performanceComparison = com.lumina.ui.viewmodel.session.StreamPerformanceComparison(
        scope,
        com.lumina.ui.viewmodel.session.NativeStreamPerformanceBackend(
            engine = { engine.takeIf { container.stateFlow.value.connectionStatus == ConnectionStatus.CONNECTED } },
            inputAllowed = {
                val state = container.stateFlow.value
                !state.watchOnlyMode &&
                    com.lumina.domain.security.SessionPermissionPolicy.checkInput(state.permissions) ==
                    com.lumina.domain.security.PermissionDecision.Allow
            },
        ),
    )

    /** Independent Sunshine surface; semantic companion controls remain usable without it. */
    val sunshineStreamController = SunshineStreamController()

    /**
     * The ONE session-owned literal input dispatcher: every literal sender
     * (remote hardware keys, gestures, chords, key accessories, text
     * submissions) funnels here, and the route is chosen once per batch from
     * live state — streaming Sunshine, else the session connection, else an
     * explicit failure. The dispatcher's EXCLUSIVE INPUT TRANSACTION
     * serializes the whole mutable path (route selection, cleanup sweep,
     * ledger planning, delivery await, commit), re-checking permission and
     * route availability after the boundary is acquired; teardown/close/revocation
     * paths never acquire that boundary, so emergency closure cannot block
     * behind a stalled delivery.
     */
    private val literalInputDispatcher = SessionLiteralInputDispatcher(
        sunshineRoute = {
            sunshineStreamController.state.value
                .takeIf { it.phase == SunshineStreamPhase.STREAMING }
                ?.let { SunshineLiteralRoute(it.sessionGeneration, sunshineStreamController) }
        },
        deliverOverSunshineStream = { events, sessionGeneration ->
            sunshineStreamController.sendInputsAwaitingDelivery(events, onlySessionGeneration = sessionGeneration)
        },
        activeEngine = { engine },
        inputPermitted = {
            // Re-checked under the transaction boundary: the batch may have
            // queued behind a stalled earlier dispatch while the viewer's
            // input rights or the connection went away.
            val current = container.stateFlow.value
            !sessionBackgrounded && current.connectionStatus == ConnectionStatus.CONNECTED && current.permissions.allowsInput()
        },
        heldStateHandoff = { handoff ->
            // Diagnostics only: an unconfirmed handoff means the old route
            // was unreachable and its teardown owns the release — surfaced
            // here instead of being claimed as a clean switch.
            interactionLogger.action(
                "session.input",
                "route_handoff",
                mapOf(
                    "route" to handoff.route.name,
                    "releases" to handoff.releases.size.toString(),
                    "confirmed" to handoff.confirmed.toString(),
                ) + (handoff.reason?.let { mapOf("reason" to it) } ?: emptyMap()),
            )
        },
    )

    /** Cross-thread flag: set from Main during composition disposal, read by intents. */
    @Volatile
    private var closed = false
    private var lastProfile: ConnectionProfile? = null

    /** Preserved across reconnects so a companion session never silently becomes video. */
    private var companionSession = false

    init {
        scope.launch {
            container.stateFlow
                .map { it.connectionStatus == ConnectionStatus.CONNECTED && it.permissions.allowsInput() && !it.watchOnlyMode }
                .distinctUntilChanged()
                .collect { allowed ->
                    if (!allowed) {
                        flushRemoteModifiers().join()
                        literalInputDispatcher.releaseHeld()
                    }
                }
        }
    }

    /** 0-based count of auto-reconnect attempts used this session. */
    @Volatile
    private var autoReconnectAttempts = 0

    init {
        scope.launch {
            // SessionFeatureController clears cursors in Orbit state when Together
            // mode is turned off; the canvas reads the side-channel now, so mirror
            // that clear here. Setting an unchanged value is a no-op for collectors.
            container.stateFlow.collect { state ->
                if (!state.collaborationEnabled) clearCollaboratorCursors()
            }
        }
    }

    /** Sunshine phases in which video was wanted and a stream is live or starting: only these are health-relevant. */
    private val sunshineVideoLivePhases =
        setOf(
            SunshineStreamPhase.WAITING_FOR_SURFACE,
            SunshineStreamPhase.CONNECTING,
            SunshineStreamPhase.STREAMING,
        )

    init {
        scope.launch {
            // The Sunshine controller's own state is the ONLY signal source
            // for the Sunshine path's health: a decoded-frames bump is a
            // frame arrival, and a phase change restarts that path's grace
            // clock (a fresh connect attempt is not an interruption, no
            // matter how long the previous one sat). Nothing from the
            // session's companion connection — connection state, metrics,
            // input activity — is ever written here.
            var lastPhase = sunshineStreamController.state.value.phase
            var lastDecoded = -1L
            sunshineStreamController.state.collect { stream ->
                if (stream.phase != lastPhase) {
                    lastPhase = stream.phase
                    sunshinePathStartedAtMs = videoStallNowMs()
                    lastSunshineFrameAtMs = 0L
                }
                if (stream.decodedFrames != lastDecoded) {
                    lastDecoded = stream.decodedFrames
                    lastSunshineFrameAtMs = videoStallNowMs()
                }
            }
        }
        scope.launch {
            // Health watcher: one state read per tick, no Orbit traffic;
            // only a health CHANGE ever escapes. The plain reads of engine/
            // companionSession are fine to glimpse one tick late — the
            // watcher only arms on them, it never mutates. NOTE the
            // isolation: the Sunshine path is evaluated purely from its own
            // phase/decode clocks; the session connection gates only the
            // NATIVE path. Companion activity (metrics, input, snapshots)
            // is not an input to any path.
            while (true) {
                delay(VIDEO_HEALTH_WATCH_TICK_MS)
                val state = container.stateFlow.value
                maybeVoidNativeObservationsForGenerationChange(state, engine)
                val connected = state.connectionStatus == ConnectionStatus.CONNECTED
                val nativeVideoWanted = connected && !companionSession && state.nativeVideoEnabled && engine != null
                val sunshineVideoWanted =
                    state.sunshineVideoEnabled &&
                        sunshineStreamController.state.value.phase in sunshineVideoLivePhases
                val nowMs = videoStallNowMs()
                val paths = buildList {
                    if (nativeVideoWanted) {
                        add(
                            videoHealthDecision(
                                connected = connected,
                                videoWanted = true,
                                lastFramePresentedAtMs = lastNativeFrameAtMs,
                                lastCaptureIdleHealthyAtMs = lastCaptureIdleHealthyAtMs,
                                videoPathStartedAtMs = nativePathStartedAtMs,
                                nowMs = nowMs,
                            ),
                        )
                    }
                    if (sunshineVideoWanted) {
                        add(
                            sunshineVideoHealth(
                                sunshineVideoWanted = true,
                                lastFramePresentedAtMs = lastSunshineFrameAtMs,
                                sunshinePathStartedAtMs = sunshinePathStartedAtMs,
                                nowMs = nowMs,
                            ),
                        )
                    }
                }
                val health = mergedVideoHealth(paths)
                if (videoHealthSink.value != health) videoHealthSink.value = health
            }
        }
    }

    /** Config snapshot used by the in-flight auto-reconnect decision chain. */
    @Volatile
    private var lastAutoReconnectConfig: LuminaConfig? = null

    /**
     * Transient-failure copy that armed the in-flight chain. The post-delay
     * re-consult must see it, not the "Reconnecting…" status text that
     * [beginAutoReconnectAttempt] writes into the UI state meanwhile — the
     * status copy carries no reconnectable keyword, so consulting it would
     * silently SKIP every retry.
     */
    @Volatile
    private var lastAutoReconnectMessage: String? = null

    /** Pending auto-reconnect backoff coroutine; cancelled when the user takes over. */
    private var autoReconnectJob: Job? = null

    @Volatile
    private var sessionBackgrounded = false

    @Volatile
    private var foregroundResuming = false

    @Volatile
    private var visibilityGeneration = 0L

    private var backgroundCleanupJob: Job? = null
    private var deferredConnectionEvent: Pair<ProtocolEngine, ConnectionEvent>? = null
    private val dismissedFileTransfers = mutableSetOf<String>()

    private data class AutomaticReconnectOwner(val generation: Long, val attempt: Int)

    private class ConnectionAttemptOwner

    private data class TerminalConnectionOutcome(val hostId: String, val engine: ProtocolEngine?, val message: String)

    private data class ConnectionAttemptState(val owner: ConnectionAttemptOwner, val terminalOutcome: TerminalConnectionOutcome? = null)

    // Immutable generation tokens distinguish replacement/manual attempts while
    // retaining one terminal outcome across background/foreground notifications.
    private val connectionAttemptState = MutableStateFlow(ConnectionAttemptState(ConnectionAttemptOwner()))

    private fun retireConnectionAttempt(): ConnectionAttemptOwner = ConnectionAttemptOwner().also {
        connectionAttemptState.value = ConnectionAttemptState(it)
    }

    private fun retainTerminalConnectionOutcome(
        owner: ConnectionAttemptOwner,
        hostId: String,
        engine: ProtocolEngine?,
        message: String,
    ): Boolean {
        val outcome = TerminalConnectionOutcome(hostId, engine, message)
        while (true) {
            val current = connectionAttemptState.value
            if (current.owner !== owner) return false
            if (connectionAttemptState.compareAndSet(current, current.copy(terminalOutcome = outcome))) return true
        }
    }

    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.publishTerminalConnectionOutcome(): Boolean {
        val attempt = connectionAttemptState.value
        val outcome = attempt.terminalOutcome ?: return false
        if (closed ||
            state.hostId != outcome.hostId ||
            engine !== outcome.engine ||
            state.connectionStatus == ConnectionStatus.DISCONNECTED
        ) {
            return false
        }
        reduce {
            if (closed ||
                connectionAttemptState.value !== attempt ||
                state.hostId != outcome.hostId ||
                engine !== outcome.engine ||
                state.connectionStatus == ConnectionStatus.DISCONNECTED
            ) {
                state
            } else {
                state.copy(connectionStatus = ConnectionStatus.ERROR, errorMessage = outcome.message)
            }
        }
        return connectionAttemptState.value === attempt &&
            state.connectionStatus == ConnectionStatus.ERROR &&
            state.errorMessage == outcome.message
    }

    @Volatile
    private var automaticConnectOwner: AutomaticReconnectOwner? = null

    private fun automaticConnectAllowed(owner: AutomaticReconnectOwner?) =
        owner == null || (!sessionBackgrounded && owner.generation == reconnectGeneration)

    /**
     * Bumped by [disconnect] so an auto-reconnect chain whose completing intent
     * already sits in the serialized queue cannot resurrect the session.
     */
    @Volatile
    private var reconnectGeneration = 0L

    /** Current Orbit connection intent, cancellable immediately by the user. */
    @Volatile
    private var activeConnectJob: Job? = null
    private var adaptiveQuality: AdaptiveQualityController? = null
    private var adaptiveQualityLevelJob: Job? = null

    @Volatile
    private var adaptiveQualityDelivery: SessionStreamConfigDelivery? = null
    private val _adaptiveQualityLevel = MutableStateFlow(AdaptiveQualityLevel.EXCELLENT)

    /** Current adaptive quality rung (EXCELLENT→CRITICAL), driven by [AdaptiveQualityController]. */
    val adaptiveQualityLevel: StateFlow<AdaptiveQualityLevel> = _adaptiveQualityLevel.asStateFlow()
    private val _qualityPreset = MutableStateFlow(QualityPreset.AUTO)

    /** User-selected preset. AUTO adapts to the network; the others freeze the level. */
    val qualityPreset: StateFlow<QualityPreset> = _qualityPreset.asStateFlow()
    private var pendingNegotiated: NegotiatedSession? = null
    private var pendingVncNegotiated: NegotiatedSession? = null
    private data class PendingFileTransferUi(val owner: ProtocolEngine, val transfers: List<FileTransferProgress>)
    private val pendingFileTransferUi = MutableStateFlow<PendingFileTransferUi?>(null)
    private val localReceiptObservation = Mutex()
    private var localReceiptOwner: ProtocolEngine? = null
    private val observedLocalReceiptTokens = linkedSetOf<String>()

    init {
        scope.launch {
            receivedFilesHistory.exportingTokens.collect { tokens ->
                intent {
                    if (!closed) reduce { state.copy(exportingReceivedFileTokens = tokens) }
                }.join()
            }
        }
        // Exact staging cleanup stays on the control collector. Only UI publication waits
        // for Orbit, with one retained pending snapshot and at most one submitted intent.
        scope.launch(Dispatchers.Default) {
            pendingFileTransferUi.collect { pending ->
                if (pending == null) return@collect
                intent {
                    if (closed || engine !== pending.owner || state.connectionStatus == ConnectionStatus.DISCONNECTED) return@intent
                    reduce {
                        state.copy(
                            fileTransfers = mergeFileTransfers(state.fileTransfers, pending.transfers, dismissedFileTransfers),
                        )
                    }
                }.join()
            }
        }
    }

    private val engineObserver =
        SessionEngineObserver(
            scope = scope,
            framePublication = framePublication,
            onRemoteCursor = {
                remoteCursorSink.value = it
                it?.let(::followRealPointer)
            },
            onFrameCaptured = pluginCoordinator::onFrameCaptured,
            onMetrics = { metrics ->
                // Idle heartbeats (statement flag set, zeroed measurements)
                // are receipt-stamped per-event by onHostIdle below — the
                // metrics StateFlow suppresses their identical repeats
                // before this collector ever sees them — and their zeroed
                // readings must not poison the adaptive-quality controller
                // or the metrics surface.
                if (!metrics.desktopIdleHealthy) {
                    if (!performanceComparison.state.value.busy) adaptiveQuality?.updateMetrics(metrics)
                    metricsSink.value = metrics
                    // SessionUiState.metrics still feeds session diagnostics
                    // and the developer metrics panel; mirror it through Orbit
                    // only when a value those consumers render changes, so an
                    // unchanged tick skips the reduce pipeline entirely.
                    val renderKey = metricsRenderKey(metrics)
                    if (renderKey != lastMetricsRenderKey) {
                        lastMetricsRenderKey = renderKey
                        intent { reduce { state.copy(metrics = metrics) } }
                    }
                }
            },
            onHostIdle = { observation ->
                // One stamp per EVENT: every heartbeat refreshes the
                // idle-healthy clock, identical metrics values or not. Only
                // the engine's CURRENT session generation may refresh it —
                // a heartbeat that raced a session replacement (stale
                // generation) speaks for a stream this viewer replaced.
                val currentEngine = engine
                if (currentEngine != null && currentEngine.sessionGeneration == observation.sessionGeneration) {
                    lastCaptureIdleHealthyAtMs = videoStallNowMs()
                }
            },
            onFrame = frameHandler@{ frame, presets, resolved, lease ->
                // Recording may block and must never hold the publication boundary.
                if (frame.isDecodedPicture) sessionMedia.maybeRecordVideoFrame(frame)
                var presetsChanged = false
                val published = lease.publish {
                    val current = frameSink.value
                    if (!frame.isDecodedPicture &&
                        current?.isDecodedPicture == true &&
                        current.nativeSessionGeneration == frame.nativeSessionGeneration &&
                        current.width == frame.width &&
                        current.height == frame.height
                    ) {
                        return@publish
                    }
                    // Validate ownership and publish picture/liveness together: a retry
                    // can clear the sink while synchronous recording is still finishing.
                    if (frame.isDecodedPicture) lastNativeFrameAtMs = videoStallNowMs()
                    // Frames bypass Orbit so they do not contend with input intents.
                    frameSink.value = frame
                    presetsChanged = presets != lastFramePresets || resolved != lastFrameViewport
                    if (presetsChanged) {
                        lastFramePresets = presets
                        lastFrameViewport = resolved
                    }
                }
                if (!published) return@frameHandler
                // Viewport/display presets change rarely (only on a resolution change), so only
                // enqueue a reduce when they actually differ — keeps frames off the intent queue.
                if (presetsChanged) {
                    intent {
                        if (!lease.isCurrent) return@intent
                        reduce {
                            state.copy(
                                availableViewportPresets = presets,
                                viewportPreset = resolved,
                            )
                        }
                    }
                }
            },
            onDisplays = { displays ->
                intent {
                    reduce {
                        val keepSelection = displays.any { it.index == state.selectedDisplayIndex }
                        state.copy(
                            displays = displays,
                            selectedDisplayIndex =
                            when {
                                keepSelection -> state.selectedDisplayIndex
                                else -> displays.firstOrNull()?.index ?: 0
                            },
                        )
                    }
                }
            },
            onClipboardPreview = { preview, showToast ->
                intent {
                    reduce { state.copy(clipboardPreview = preview) }
                    // Android 13+ shows its own copy confirmation; a second notice would double it.
                    if (showToast && !com.lumina.ui.platform.systemConfirmsCopies) {
                        // Short, like Chrome Remote Desktop: the text is already on this device.
                        postSideEffect(SessionSideEffect.ShowToast("Copied from your computer"))
                    }
                }
            },
            onFileTransfer = { owner, transfers ->
                sessionRemoteIo.onFileTransfers(owner, transfers)
                localReceiptObservation.withLock {
                    if (!closed && engine === owner) {
                        if (localReceiptOwner !== owner) {
                            localReceiptOwner = owner
                            observedLocalReceiptTokens.clear()
                        }
                        val current = container.stateFlow.value
                        val attempted = receivedFilesHistory.recordCompleted(
                            current.hostId,
                            current.hostDisplayName,
                            transfers.filter { (it.receivedFileToken ?: it.receivedFolderToken) !in observedLocalReceiptTokens },
                            isCurrentOwner = { !closed && engine === owner },
                        )
                        if (!closed && engine === owner) {
                            observedLocalReceiptTokens.addAll(attempted)
                            while (observedLocalReceiptTokens.size >
                                64
                            ) {
                                observedLocalReceiptTokens.remove(observedLocalReceiptTokens.first())
                            }
                        }
                    }
                }
                pendingFileTransferUi.update { previous ->
                    if (closed || engine !== owner) {
                        previous
                    } else {
                        val retained = previous?.takeIf { it.owner === owner }?.transfers.orEmpty()
                        PendingFileTransferUi(owner, mergeFileTransfers(retained, transfers, emptySet()))
                    }
                }
            },
            onCollabCursor = { cursor ->
                // Cursor moves bypass the Orbit intent queue, mirroring frames:
                // only RemoteDesktopCanvas paints them, and it reads the flow in
                // its draw phase.
                publishCollaboratorCursor(cursor)
            },
            onClipboardSyncActive = { active ->
                intent { reduce { state.copy(clipboardSyncActive = active) } }
            },
            onRemoteAudio = { frame ->
                sessionMedia.maybeRecordAudioFrame(frame)
                sessionMedia.playRemoteAudio(frame)?.let { error ->
                    intent {
                        reduce { state.copy(audioEnabled = false) }
                        engine?.stopAudio()
                        postSideEffect(SessionSideEffect.ShowToast(error))
                    }
                }
            },
            onChat = { message ->
                intent {
                    reduce {
                        state.copy(chatMessages = state.chatMessages + message)
                    }
                }
            },
            onConnectionEvent = ::onEngineConnectionEvent,
        )

    // ── Domain delegates ───────────────────────────────────────────────────────
    // Each controller owns one feature slice (viewport, features, tunnels, chat,
    // display picker, finder, Sunshine pairing/stream) and mutates this VM's Orbit state through the shared
    // OrbitContainerHost (this). Public methods below delegate to them.
    private val viewportController =
        SessionViewportController(
            host = this,
            scope = scope,
            configRepository = configRepository,
            interactionLogger = interactionLogger,
            frameProvider = { frameSink.value },
        )
    private val featureController =
        SessionFeatureController(
            host = this,
            scope = scope,
            sessionMedia = sessionMedia,
            interactionLogger = interactionLogger,
            rustBridge = rustBridge,
            engineProvider = { engine },
        )
    private val tunnelController =
        SessionTunnelController(
            host = this,
            scope = scope,
            rustBridge = rustBridge,
        )
    private val chatController =
        SessionChatController(
            host = this,
            scope = scope,
            rustBridge = rustBridge,
        )
    private val displayController =
        SessionDisplayController(
            host = this,
            scope = scope,
            engineProvider = { engine },
        )
    private val finderController =
        SessionFinderController(
            host = this,
            scope = scope,
            sessionRemoteIo = sessionRemoteIo,
            interactionLogger = interactionLogger,
            engineProvider = { engine },
        )
    private val sunshineOrchestrator =
        SunshineSessionOrchestrator(
            host = this,
            scope = scope,
            credentialVault = credentialVault,
            streamController = sunshineStreamController,
            companionSessionProvider = { companionSession },
            streamQualityProvider = { StreamQualityProfiles.resolve(configRepository.getConfig().streaming) },
        )

    fun connect(
        hostId: String,
        profile: ConnectionProfile? = null,
        companionMode: Boolean = false,
        launchCredential: SessionLaunchCredential? = null,
    ): Job {
        activeConnectJob?.takeIf { it.isActive }?.let { return it }
        retireConnectionAttempt()
        reconnectGeneration++
        automaticConnectOwner = null
        deferredConnectionEvent = null
        lastAutoReconnectMessage = null
        lastAutoReconnectConfig = null
        return trackConnectJob(connectInternal(hostId, profile, companionMode, launchCredential?.consume(hostId)))
    }

    private fun trackConnectJob(job: Job): Job {
        activeConnectJob = job
        job.invokeOnCompletion { if (activeConnectJob === job) activeConnectJob = null }
        return job
    }

    private fun connectInternal(
        hostId: String,
        profile: ConnectionProfile? = null,
        companionMode: Boolean = false,
        launchCredential: SessionLaunchCredential.Value? = null,
        allowFromDisconnected: Boolean = false,
        automaticOwner: AutomaticReconnectOwner? = null,
    ): Job = intent {
        if (closed || !automaticConnectAllowed(automaticOwner)) return@intent
        // Manual connect / first connect resets the auto-reconnect budget.
        // Reconnect attempts pass through here too — only clear when not already reconnecting.
        if (state.connectionStatus != ConnectionStatus.RECONNECTING) {
            autoReconnectAttempts = 0
        }
        if (state.connectionStatus == ConnectionStatus.CONNECTING ||
            state.connectionStatus == ConnectionStatus.NEGOTIATING ||
            state.connectionStatus == ConnectionStatus.CONNECTED
        ) {
            return@intent
        }
        // A finished session stays finished: only the explicit retry path and the
        // auto-reconnect chain may reconnect from DISCONNECTED. A blank stored
        // host or a different host is a new session, not a resurrection.
        if (state.connectionStatus == ConnectionStatus.DISCONNECTED &&
            !allowFromDisconnected &&
            state.hostId == hostId
        ) {
            return@intent
        }
        automaticOwner?.let { autoReconnectAttempts = it.attempt + 1 }
        val videoAddress = sunshineAddressOf(hostId)
            ?: plainSunshineCandidate(hostId).takeIf { profile == null && launchCredential == null }
        val pairedHost = videoAddress?.let { sessionConnect.pairedHostForSunshine(it) }
        if (pairedHost != null) {
            if (credentialVault.sunshineIdentity(pairedHost) == null) {
                credentialVault.sunshineIdentity(sunshineHostId(videoAddress))?.let {
                    credentialVault.saveSunshineIdentity(pairedHost, pairedHost, it)
                }
            }
            trackConnectJob(
                connectInternal(
                    pairedHost,
                    companionMode = true,
                    allowFromDisconnected = allowFromDisconnected,
                    automaticOwner = automaticOwner,
                ),
            )
            return@intent
        }
        val attemptOwner = retireConnectionAttempt()
        if (state.connectionStatus != ConnectionStatus.RECONNECTING) companionSession = companionMode
        // Video defaults on only for a genuinely new session; a reconnect attempt
        // or retry of the same session keeps the person's explicit choice (RVW-D).
        val sunshineVideoOnConnect = nextSunshineVideoEnabled(
            previousValue = state.sunshineVideoEnabled,
            previousHostId = state.hostId,
            nextHostId = hostId,
            previousCompanionMode = state.companionMode,
            nextCompanionMode = companionSession,
            reconnecting = state.connectionStatus == ConnectionStatus.RECONNECTING,
        )

        val resolvedProfile = launchCredential?.profile ?: profile ?: sessionConnect.resolveProfile(hostId)
        val browserScreenViewOnly = resolvedProfile.pairingAuthority == com.lumina.domain.model.PairingAuthorityKind.BROWSER_SCREEN
        if (browserScreenViewOnly) companionSession = false
        ++nativeMediaSequence
        val nativeVideoOnConnect = if (state.connectionStatus == ConnectionStatus.RECONNECTING) state.nativeVideoEnabled else true
        lastProfile = resolvedProfile
        interactionLogger.setSessionContext(hostId = hostId)
        interactionLogger.action("screen.session", "session.connect_start", mapOf("host_id" to hostId))
        val config = configRepository.getConfig()
        val viewerConfig = config.viewer
        val savedPresetId = viewerConfig.lastViewportPresetId
        val pointerMode = if (viewerConfig.lastPointerMode.isBlank() && !prefersOnScreenKeyboard) {
            RemotePointerMode.ABSOLUTE
        } else {
            RemotePointerMode.fromId(viewerConfig.lastPointerMode)
        }
        val displayName =
            when {
                viewerConfig.lastConnectedHostId == hostId &&
                    !viewerConfig.lastConnectedHostName.isNullOrBlank() ->
                    viewerConfig.lastConnectedHostName!!
                resolvedProfile.name.isNotBlank() && resolvedProfile.name != "Default" -> resolvedProfile.name
                else -> hostId
            }
        val vncCandidate = isVncSession(resolvedProfile, hostId)
        val rdpCandidate = !vncCandidate && isRdpSession(resolvedProfile, hostId)
        val macVncTarget = vncCandidate && isMacOsVncTarget(resolvedProfile)
        reduce {
            state.copy(
                hostId = hostId,
                hostDisplayName = displayName,
                isVncSession = vncCandidate,
                isRdpSession = rdpCandidate,
                macVncTarget = macVncTarget,
                vncSftpAvailable = vncCandidate && resolvedProfile.sshTunnel != null,
                rdpSftpAvailable = rdpCandidate && resolvedProfile.sshTunnel != null,
                connectionStatus = ConnectionStatus.CONNECTING,
                errorMessage = null,
                pendingVncAuth = null,
                pendingRdpAuth = null,
                viewportPreset = ViewportPreset.byId(savedPresetId),
                pointerMode = pointerMode,
                trackpadCursorX = 0.5f,
                trackpadCursorY = 0.5f,
                smoothScaling = viewerConfig.smoothScaling,
                notificationContentEnabled = viewerConfig.notificationContentHosts.contains(hostId),
                companionMode = companionSession,
                browserScreenViewOnly = browserScreenViewOnly,
                displays = if (browserScreenViewOnly) emptyList() else state.displays,
                watchOnlyMode = browserScreenViewOnly || (state.watchOnlyMode && !state.browserScreenViewOnly),
                permissions = if (browserScreenViewOnly) {
                    SessionPermissions.WatchOnly.copy(canChat = false)
                } else if (state.browserScreenViewOnly) {
                    SessionPermissions()
                } else {
                    state.permissions
                },
                keyboardSheetVisible = if (browserScreenViewOnly) false else state.keyboardSheetVisible,
                finderVisible = if (browserScreenViewOnly) false else state.finderVisible,
                chatVisible = if (browserScreenViewOnly) false else state.chatVisible,
                pendingCertTrust = null,
                companionDeckVisible = companionSession,
                sunshineOnly = false,
                companionFavorites = viewerConfig.companionFavorites[hostId].orEmpty(),
                companionDeckLayout = viewerConfig.companionDeckLayout(hostId),
                companionSnapshot = null,
                companionTextSubmissions = emptyMap(),
                literalInputInterruption = null,
                companionFeedback = null,
                companionPreviewLoading = false,
                companionPreview = null,
                companionPreviewError = null,
                companionErrorMessage = null,
                sunshineServerInfo = null,
                sunshineIdentityAvailable = false,
                sunshinePairing = false,
                sunshinePairingPin = null,
                sunshineErrorMessage = null,
                sunshineSelectedCodec = null,
                sunshineVideoEnabled = sunshineVideoOnConnect,
                nativeVideoSession = false,
                nativeVideoEnabled = nativeVideoOnConnect,
                nativeVideoChanging = false,
                nativeVideoError = null,
            )
        }
        sunshineOrchestrator.resetAutoStartAttempt()
        pluginCoordinator.ensureBuiltins()

        // A computer may run Sunshine, Lumina, or both. One saved as Sunshine opens straight into
        // it; a typed address is asked first, and a Sunshine answer is remembered by its name.
        val sunshineAddress = sunshineAddressOf(hostId)
            ?: plainSunshineCandidate(hostId).takeIf { profile == null && launchCredential == null && !vncCandidate && !rdpCandidate }
                ?.let { address ->
                    sunshineOrchestrator.probeHost(address).getOrNull()?.let { info ->
                        sessionConnect.saveSunshineHost(address, info.name)
                        address to info.name
                    }?.first
                }
        if (sunshineAddress != null) {
            startSunshineOnly(sunshineAddress, displayName.takeUnless { it == hostId || it == sunshineAddress })
            return@intent
        }

        val streaming = config.streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        val vncPassword = if (vncCandidate) launchCredential?.password ?: sessionConnect.vncPassword(hostId) else null
        val rdpPassword = if (rdpCandidate) launchCredential?.password ?: sessionConnect.rdpPassword(hostId) else null
        if (vncCandidate && vncPassword.isNullOrBlank() && resolvedProfile.vncAuthMode != VncAuthMode.NONE) {
            reduce {
                state.copy(
                    connectionStatus = ConnectionStatus.NEGOTIATING,
                    pendingVncAuth =
                    PendingVncAuth(
                        hostId = hostId,
                        displayName = displayName,
                        authMode = resolvedProfile.vncAuthMode,
                        username = resolvedProfile.vncUsername,
                    ),
                )
            }
            return@intent
        }
        if (rdpCandidate && rdpPassword.isNullOrBlank()) {
            reduce {
                state.copy(
                    connectionStatus = ConnectionStatus.NEGOTIATING,
                    pendingRdpAuth =
                    PendingRdpAuth(
                        hostId = hostId,
                        displayName = displayName,
                        username = resolvedProfile.rdpUsername,
                        domain = resolvedProfile.rdpDomain,
                    ),
                )
            }
            return@intent
        }
        val negotiated =
            try {
                sessionConnect.negotiateConnect(
                    profile = resolvedProfile,
                    config = config,
                    vncPassword = vncPassword,
                    rdpPassword = rdpPassword,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (closed || !automaticConnectAllowed(automaticOwner) || connectionAttemptState.value.owner !== attemptOwner) return@intent
                val message = classifyConnectionError(error)
                val retryReason = SessionLifecyclePolicy.reconnectReason(error, message)
                if (retryReason == null) {
                    if (!retainTerminalConnectionOutcome(attemptOwner, hostId, engine, message)) return@intent
                    automaticConnectOwner = null
                    lastAutoReconnectMessage = null
                    lastAutoReconnectConfig = null
                }
                interactionLogger.state(
                    "screen.session",
                    "connection_status",
                    mapOf("status" to ConnectionStatus.ERROR.name, "error" to message),
                )
                reduce {
                    if (closed || !automaticConnectAllowed(automaticOwner) || connectionAttemptState.value.owner !== attemptOwner) {
                        state
                    } else {
                        state.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            errorMessage = message,
                        )
                    }
                }
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (closed || !automaticConnectAllowed(automaticOwner) || connectionAttemptState.value.owner !== attemptOwner) return@intent
                postSideEffect(SessionSideEffect.ShowToast(message))
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                if (closed || !automaticConnectAllowed(automaticOwner) || connectionAttemptState.value.owner !== attemptOwner) return@intent
                if (retryReason != null) scheduleAutoReconnect(retryReason)
                return@intent
            }

        reduce {
            state.copy(
                connectionPath = negotiated.connectionPath,
                resolvedEndpoint = negotiated.hostAddress ?: negotiated.relayEndpoint,
                streamQualityLabel =
                "${qualityProfile.label} · " +
                    "${negotiated.agreed.maxResolution.width}×${negotiated.agreed.maxResolution.height}",
            )
        }

        // Browser authority was validated by ConnectToHostUseCase against the
        // confirmed view-only grant and endpoint key. Native hosts still need DER.
        if (negotiated.agreed.e2ee &&
            negotiated.agreed.transport != TransportType.VNC &&
            negotiated.pairingAuthority != com.lumina.domain.model.PairingAuthorityKind.BROWSER_SCREEN
        ) {
            val fingerprint =
                runCatching {
                    val certPath = negotiated.hostCertB64?.let {
                        requireNotNull(stageRelayHostCert(it)) { "Could not stage paired host certificate" }
                    }?.let(::resolveHostCertPath)
                        ?: requireNotNull(negotiated.certPath) { "This computer needs a paired host certificate" }
                            .let(::resolveHostCertPath)
                    rustBridge.certFingerprint(certPath)
                }.getOrElse {
                    // No pinned certificate: Lumina on that computer hasn't been paired with this device.
                    println("LUMINADEBUG not paired hostId=$hostId addr=${negotiated.hostAddress} cert=${negotiated.certPath} b64=${negotiated.hostCertB64 != null} err=$it")
                    accessAddress = negotiated.hostAddress
                    val message = NOT_PAIRED_MESSAGE
                    reduce {
                        state.copy(connectionStatus = ConnectionStatus.ERROR, errorMessage = message)
                    }
                    postSideEffect(SessionSideEffect.ShowToast(message))
                    return@intent
                }
            when (
                SessionLifecyclePolicy.certTrustDecision(
                    hostId = hostId,
                    observedFingerprint = fingerprint,
                    pinnedFingerprints = config.security.trustedCertFingerprints,
                )
            ) {
                CertTrustDecision.MISMATCH -> {
                    val message = "Host certificate fingerprint mismatch."
                    reduce {
                        state.copy(connectionStatus = ConnectionStatus.ERROR, errorMessage = message)
                    }
                    postSideEffect(SessionSideEffect.ShowToast(message))
                    return@intent
                }
                CertTrustDecision.NEEDS_PROMPT -> {
                    pendingNegotiated = negotiated
                    reduce {
                        state.copy(
                            connectionStatus = ConnectionStatus.NEGOTIATING,
                            pendingCertTrust =
                            PendingCertTrust(
                                hostId = hostId,
                                displayName = state.hostDisplayName,
                                fingerprint = fingerprint,
                            ),
                        )
                    }
                    return@intent
                }
                CertTrustDecision.TRUSTED -> Unit
            }
        }

        pendingVncNegotiated = negotiated
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        openProtocolConnection(
            hostId = hostId,
            profile = resolvedProfile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
            automaticOwner = automaticOwner,
            attemptOwner = attemptOwner,
        )
    }

    fun submitVncPassword(password: String, username: String? = null) = intent {
        val pending = state.pendingVncAuth ?: return@intent
        val profile = lastProfile ?: sessionConnect.resolveProfile(pending.hostId)
        val config = configRepository.getConfig()
        val streaming = config.streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        reduce {
            state.copy(
                pendingVncAuth = null,
                connectionStatus = ConnectionStatus.CONNECTING,
                errorMessage = null,
            )
        }
        val negotiated =
            try {
                sessionConnect.negotiateConnect(
                    profile =
                    profile.copy(
                        vncUsername = username ?: profile.vncUsername,
                    ),
                    config = config,
                    vncPassword = password,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = classifyConnectionError(error)
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        errorMessage = message,
                        pendingVncAuth = pending,
                    )
                }
                postSideEffect(SessionSideEffect.ShowToast(message))
                return@intent
            }
        pendingVncNegotiated = negotiated
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        openProtocolConnection(
            hostId = pending.hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
        )
    }

    fun dismissVncAuth() = intent {
        reduce {
            state.copy(
                pendingVncAuth = null,
                connectionStatus = ConnectionStatus.DISCONNECTED,
                errorMessage = "Connection cancelled — credentials were not provided.",
            )
        }
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

    // ── Permission requests ────────────────────────────────────────────────────

    /**
     * Host: respond to an interactive permission request from a viewer. An
     * "always" grant is recorded on the live permission profile for the rest of
     * the session; the dialog is dismissed either way and the decision is sent
     * back over the control channel.
     */
    fun respondToPermissionRequest(granted: Boolean, always: Boolean) = intent {
        if (state.browserScreenViewOnly) return@intent
        val pending = state.pendingPermissionRequest
        reduce {
            val perms =
                if (pending != null && granted && always) {
                    state.permissions.withGrant(pending.action, always = true)
                } else {
                    state.permissions
                }
            state.copy(permissions = perms, pendingPermissionRequest = null)
        }
        if (pending != null) {
            val action = pending.action
            scope.launch {
                runCatching {
                    engine?.sendPermissionResponse(
                        action = action,
                        granted = granted,
                        scope =
                        if (always) {
                            com.lumina.engine.protocol.PermissionScope.ALWAYS
                        } else {
                            com.lumina.engine.protocol.PermissionScope.ONCE
                        },
                    )
                }
            }
        }
    }

    /** Surface a viewer's permission request to the host UI for a decision. */
    fun showPermissionRequest(action: String, reason: String, requestId: String = "") = intent {
        if (state.browserScreenViewOnly) return@intent
        reduce {
            state.copy(pendingPermissionRequest = PendingPermissionRequest(action, reason, requestId))
        }
    }

    /** Viewer: request an action the current profile denies. */
    fun requestPermission(action: String, reason: String) {
        if (container.stateFlow.value.browserScreenViewOnly) return
        scope.launch {
            runCatching { engine?.sendPermissionRequest(action, reason) }
        }
    }

    // ── Connection queue ───────────────────────────────────────────────────────

    /** Reflect the viewer's position in the relay connection queue (null once promoted). */
    fun setQueuePosition(position: Int?) = intent {
        reduce { state.copy(queuePosition = position) }
    }

    fun submitRdpPassword(password: String, username: String, domain: String?) = intent {
        val pending = state.pendingRdpAuth ?: return@intent
        val profile = lastProfile ?: sessionConnect.resolveProfile(pending.hostId)
        val config = configRepository.getConfig()
        val streaming = config.streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        reduce {
            state.copy(
                pendingRdpAuth = null,
                connectionStatus = ConnectionStatus.CONNECTING,
                errorMessage = null,
            )
        }
        val negotiated =
            try {
                sessionConnect.negotiateConnect(
                    profile =
                    profile.copy(
                        rdpUsername = username,
                        rdpDomain = domain,
                    ),
                    config = config,
                    rdpPassword = password,
                )
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = classifyConnectionError(error)
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        errorMessage = message,
                        pendingRdpAuth = pending,
                    )
                }
                postSideEffect(SessionSideEffect.ShowToast(message))
                return@intent
            }
        scope.launch {
            runCatching {
                credentialVault.saveRdpPassword(pending.hostId, pending.displayName, password)
            }.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(error.message ?: "Couldn’t save the RDP password on this device."),
                )
            }
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        openProtocolConnection(
            hostId = pending.hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
        )
    }

    fun dismissRdpAuth() = intent {
        reduce {
            state.copy(
                pendingRdpAuth = null,
                connectionStatus = ConnectionStatus.DISCONNECTED,
                errorMessage = "Connection cancelled — credentials were not provided.",
            )
        }
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

    fun confirmCertTrust() = intent {
        val pending = state.pendingCertTrust ?: return@intent
        val negotiated = pendingNegotiated ?: return@intent
        val profile = lastProfile ?: return@intent
        configRepository.updateConfig { current ->
            current.copy(
                security =
                current.security.copy(
                    trustedCertFingerprints =
                    current.security.trustedCertFingerprints +
                        (pending.hostId to pending.fingerprint),
                ),
            )
        }
        reduce { state.copy(pendingCertTrust = null) }
        val streaming = configRepository.getConfig().streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        openProtocolConnection(
            hostId = pending.hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
        )
    }

    fun rejectCertTrust() = intent {
        pendingNegotiated = null
        reduce {
            state.copy(
                pendingCertTrust = null,
                connectionStatus = ConnectionStatus.DISCONNECTED,
                errorMessage = "Connection cancelled — host certificate was not trusted.",
            )
        }
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

    private fun openProtocolConnection(
        hostId: String,
        profile: ConnectionProfile,
        negotiated: NegotiatedSession,
        streaming: StreamingSettings,
        qualityProfile: StreamQualityProfile,
        automaticOwner: AutomaticReconnectOwner? = null,
        attemptOwner: ConnectionAttemptOwner = connectionAttemptState.value.owner,
    ) = trackConnectJob(
        intent {
            if (closed || !automaticConnectAllowed(automaticOwner) || connectionAttemptState.value.owner !== attemptOwner) return@intent
            stopAdaptiveQuality()
            val relayEndpoint = negotiated.relayEndpoint
            if (relayEndpoint != null) {
                connectivity.connectViaRelay(profile.hostId, relayEndpoint)
            } else {
                connectivity.connectP2P(profile.hostId)
            }

            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!automaticConnectAllowed(automaticOwner)) return@intent
            val protocolEngine =
                engineFactory.create(
                    transport = negotiated.agreed.transport,
                    capabilities = negotiated.agreed,
                )
            engine = protocolEngine
            protocolEngine.setAppForeground(!sessionBackgrounded)
            kotlinx.coroutines.currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is kotlinx.coroutines.CancellationException) {
                    teardownScope.launch { runCatching { disposeProtocolEngine(protocolEngine) } }
                }
            }
            // Transmission-boundary consent (N06): the host itself omits
            // notification content unless this computer's session opted in.
            protocolEngine.setNotificationContentSubscription(state.notificationContentEnabled)

            val vncSession = negotiated.agreed.transport == TransportType.VNC
            val rdpSession = negotiated.agreed.transport == TransportType.RDP
            val protocolBridgeSession = vncSession || rdpSession
            reduce {
                state.copy(
                    isVncSession = vncSession,
                    isRdpSession = rdpSession,
                    vncSftpAvailable = vncSession && negotiated.sshTunnel != null,
                    rdpSftpAvailable = rdpSession && negotiated.sshTunnel != null,
                    nativeVideoSession = !companionSession && negotiated.agreed.transport == TransportType.QUIC,
                    companionDeckVisible = companionSession || (!companionSession && negotiated.agreed.transport == TransportType.QUIC),
                )
            }
            if (!automaticConnectAllowed(automaticOwner)) {
                teardownScope.launch { runCatching { disposeProtocolEngine(protocolEngine) } }
                return@intent
            }
            val connectResult =
                if (companionSession) {
                    protocolEngine.connectDesktopCompanion(negotiated)
                } else {
                    protocolEngine.connect(negotiated)
                }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            fun ownsConnectionAttempt() = !closed &&
                automaticConnectAllowed(automaticOwner) &&
                connectionAttemptState.value.owner === attemptOwner &&
                engine === protocolEngine
            if (!ownsConnectionAttempt()) return@intent
            val readyResult = if (connectResult.isSuccess) {
                // Retained native closure feedback must be observed before optional
                // post-connect control operations can fail on a just-closed peer.
                engineObserver.observeConnectionEvents(protocolEngine)
                if (state.nativeVideoSession && !state.nativeVideoEnabled) {
                    try {
                        protocolEngine.setDesktopVideoEnabled(false)
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                } else {
                    connectResult
                }
            } else {
                connectResult
            }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (!ownsConnectionAttempt()) return@intent
            readyResult
                .onSuccess {
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    // The configuration sender captures the authenticated engine
                    // generation, so bind it only after connect has established it.
                    val adaptiveActive = setupAdaptiveQuality(
                        protocolEngine = protocolEngine,
                        ceiling = negotiated.agreed,
                        adaptiveEnabled = streaming.adaptiveQuality && !protocolBridgeSession,
                        lockFrameRate = streaming.frameRateLock,
                    )
                    reduce { state.copy(adaptiveQualityActive = adaptiveActive) }
                    val connectedEndpoint = protocolEngine.connectedEndpoint
                    interactionLogger.setSessionContext(sessionId = negotiated.sessionId, hostId = hostId)
                    interactionLogger.state(
                        "screen.session",
                        "connection_status",
                        mapOf(
                            "status" to ConnectionStatus.CONNECTED.name,
                            "session_id" to negotiated.sessionId,
                            "transport" to negotiated.agreed.transport.name,
                        ),
                    )
                    configRepository.updateConfig { config ->
                        config.copy(
                            viewer =
                            config.viewer.copy(
                                lastConnectedHostId = hostId,
                                lastConnectedHostName = config.viewer.lastConnectedHostName ?: hostId,
                            ),
                        )
                    }
                    negotiated.vncPassword?.let { savedPassword ->
                        scope.launch {
                            runCatching {
                                credentialVault.saveVncPassword(
                                    hostId = hostId,
                                    displayName = state.hostDisplayName,
                                    password = savedPassword,
                                )
                            }.onFailure { error ->
                                kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                if (error is kotlinx.coroutines.CancellationException) throw error
                                postSideEffect(
                                    SessionSideEffect.ShowToast(
                                        error.message ?: "Couldn’t save the VNC password on this device.",
                                    ),
                                )
                            }
                        }
                    }
                    val bridgeRecording = protocolBridgeSession && isSessionRecordingExportSupported()
                    if (engine !== protocolEngine || !protocolEngine.isConnected) return@onSuccess
                    autoReconnectAttempts = 0
                    automaticConnectOwner = null
                    lastAutoReconnectMessage = null
                    lastAutoReconnectConfig = null
                    reduce {
                        state.copy(
                            connectionStatus = ConnectionStatus.CONNECTED,
                            resolvedEndpoint = connectedEndpoint ?: state.resolvedEndpoint,
                            connectionPath = if (connectedEndpoint != null && negotiated.agreed.transport == TransportType.QUIC) {
                                com.lumina.connectivity.util.authenticatedEndpointPath(connectedEndpoint, negotiated.connectionPath)
                            } else {
                                state.connectionPath
                            },
                            collaborationSupported = negotiated.agreed.collaboration && !protocolBridgeSession,
                            collaborationEnabled = false,
                            audioSupported =
                            (negotiated.agreed.bidirectionalAudio && !protocolBridgeSession) ||
                                rdpSession,
                            audioEnabled = false,
                            recordingSupported =
                            if (protocolBridgeSession) {
                                bridgeRecording
                            } else {
                                negotiated.agreed.recording
                            },
                            partialRecording = protocolBridgeSession,
                            recordingEnabled = false,
                        )
                    }
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    // The computer's sound plays here from the start, like every other remote
                    // desktop app; the toolbar's speaker turns it off, Settings for good.
                    val computerSound = runCatching { configRepository.getConfig().features.sessionAudio }.getOrDefault(true)
                    if (computerSound && state.audioSupported && !companionSession && !state.browserScreenViewOnly) {
                        featureController.toggleAudio()
                    }
                    // Arm the health clocks from stream start: a wanted
                    // video path that produces neither a frame nor an
                    // idle-healthy statement past the Starting grace is
                    // itself an interruption.
                    resetVideoStallWatch(armNow = true)
                    if (state.sunshineVideoEnabled && companionSession) sunshineOrchestrator.startStream(autoStart = true)
                    // The semantic deck is useful alongside video as well as in
                    // control-only mode; fetch its snapshot whenever the session
                    // transport exposes the companion API.
                    if (!state.browserScreenViewOnly) {
                        refreshDesktopCompanion()
                        if (state.finderVisible) finderController.refreshRemoteFinder()
                    }
                    pluginCoordinator.onSessionConnected(negotiated.sessionId)
                    if (!companionSession) {
                        engineObserver.observe(
                            protocolEngine = protocolEngine,
                            currentViewportPreset = { state.viewportPreset },
                        )
                    } else {
                        // Companion sessions still need lifecycle events (Reconnecting,
                        // UnrecoverableError); media/clipboard flows stay unsubscribed.
                        engineObserver.observeConnectionEvents(protocolEngine)
                    }
                }.onFailure { error ->
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    if (closed ||
                        !automaticConnectAllowed(automaticOwner) ||
                        connectionAttemptState.value.owner !== attemptOwner ||
                        engine !== protocolEngine
                    ) {
                        return@intent
                    }
                    if (vncSession && isVncAuthFailure(error)) {
                        reduce {
                            state.copy(
                                connectionStatus = ConnectionStatus.NEGOTIATING,
                                errorMessage = null,
                                pendingVncAuth =
                                PendingVncAuth(
                                    hostId = hostId,
                                    displayName = state.hostDisplayName,
                                    authMode = profile.vncAuthMode,
                                    username = profile.vncUsername,
                                ),
                            )
                        }
                        pendingVncNegotiated = negotiated
                        return@intent
                    }
                    val message = classifyConnectionError(error)
                    val retryReason = SessionLifecyclePolicy.reconnectReason(error, message)
                    if (retryReason == null) {
                        if (!retainTerminalConnectionOutcome(attemptOwner, hostId, protocolEngine, message)) return@intent
                        automaticConnectOwner = null
                        lastAutoReconnectMessage = null
                        lastAutoReconnectConfig = null
                    }
                    if (connectResult.isSuccess) {
                        // A failed restoration has already opened an authenticated
                        // connection. Retire that captured owner before publishing
                        // failure or retrying; a replaced attempt cannot stop its observer.
                        engineObserver.stopObserving()
                        teardownScope.launch { runCatching { disposeProtocolEngine(protocolEngine) } }.join()
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        if (!ownsConnectionAttempt()) return@intent
                    }
                    interactionLogger.state(
                        "screen.session",
                        "connection_status",
                        mapOf("status" to ConnectionStatus.ERROR.name, "error" to message),
                    )
                    reduce {
                        if (closed ||
                            !automaticConnectAllowed(automaticOwner) ||
                            connectionAttemptState.value.owner !== attemptOwner ||
                            engine !== protocolEngine
                        ) {
                            state
                        } else {
                            state.copy(
                                connectionStatus = ConnectionStatus.ERROR,
                                errorMessage = message,
                            )
                        }
                    }
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (closed ||
                        !automaticConnectAllowed(automaticOwner) ||
                        connectionAttemptState.value.owner !== attemptOwner ||
                        engine !== protocolEngine
                    ) {
                        return@intent
                    }
                    postSideEffect(SessionSideEffect.ShowToast(message))
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                    if (closed ||
                        !automaticConnectAllowed(automaticOwner) ||
                        connectionAttemptState.value.owner !== attemptOwner ||
                        engine !== protocolEngine
                    ) {
                        return@intent
                    }
                    if (retryReason != null) scheduleAutoReconnect(retryReason)
                }
            pendingNegotiated = null
            pendingVncNegotiated = null
        },
    )

    /** Selects a quality preset. AUTO adapts to the network; the others freeze the level. */
    fun setQualityPreset(preset: QualityPreset) = intent {
        _qualityPreset.value = preset
        adaptiveQuality?.setPreset(preset)
    }

    /**
     * Builds the per-session [AdaptiveQualityController]. Live metrics fed via the
     * session metrics flow drive it; each level change requests a new stream config and
     * publishes the level for the UI. Bridge sessions, or sessions with adaptive quality
     * disabled, get no controller and keep the default level.
     */
    private fun setupAdaptiveQuality(
        protocolEngine: ProtocolEngine,
        ceiling: Capability,
        adaptiveEnabled: Boolean,
        lockFrameRate: Boolean,
    ): Boolean {
        stopAdaptiveQuality()
        if (!adaptiveEnabled) return false
        val delivery = SessionStreamConfigDelivery(
            scope = scope,
            engine = protocolEngine,
            isCurrentSession = { !closed && engine === protocolEngine },
            isPaused = { performanceComparison.state.value.busy },
        )
        adaptiveQualityDelivery = delivery
        val requestConfig: (Int, Int, Int, Int) -> Unit = { bitrateKbps, maxFps, maxWidth, maxHeight ->
            delivery.request(
                SessionStreamConfig(
                    maxWidth = minOf(maxWidth, ceiling.maxResolution.width),
                    maxHeight = minOf(maxHeight, ceiling.maxResolution.height),
                    bitrateKbps = minOf(bitrateKbps, ceiling.targetBitrateKbps),
                    maxFps = if (lockFrameRate) ceiling.maxFps else minOf(maxFps, ceiling.maxFps),
                    colorSpace = ceiling.colorSpace.name,
                ),
            )
        }
        val controller =
            AdaptiveQualityController(
                initialPreset = _qualityPreset.value,
                onConfigChange = requestConfig,
            )
        adaptiveQuality = controller
        adaptiveQualityLevelJob =
            scope.launch {
                controller.level.collect { level ->
                    if (closed || adaptiveQuality !== controller) return@collect
                    _adaptiveQualityLevel.value = level
                    intent {
                        if (closed || adaptiveQuality !== controller) return@intent
                        reduce { state.copy(streamQualityLabel = qualityLabel(controller.currentPreset(), level)) }
                    }
                }
            }
        // Initial manual presets use the same owned delivery/retry path as
        // subsequent changes. AUTO begins at the negotiated configuration.
        if (controller.currentPreset() != QualityPreset.AUTO) {
            val level = controller.level.value
            requestConfig(level.bitrateKbps, level.maxFps, level.width, level.height)
        }
        return true
    }

    private fun stopAdaptiveQuality() {
        adaptiveQualityDelivery?.retire()
        adaptiveQualityDelivery = null
        adaptiveQualityLevelJob?.cancel()
        adaptiveQualityLevelJob = null
        adaptiveQuality = null
    }

    private fun qualityLabel(preset: QualityPreset, level: AdaptiveQualityLevel): String {
        val dims = "${level.width}×${level.height}"
        val mode =
            when (preset) {
                QualityPreset.AUTO -> "Auto"
                QualityPreset.QUALITY -> "Quality"
                QualityPreset.BALANCED -> "Balanced"
                QualityPreset.LOW_BANDWIDTH -> "Data Saver"
            }
        return if (preset == QualityPreset.AUTO) "$mode · ${level.name} ($dims)" else "$mode · $dims"
    }

    /** Engine-reported mid-session lifecycle events (reconnects, unrecoverable loss). */
    private fun onEngineConnectionEvent(owner: ProtocolEngine, event: ConnectionEvent) {
        fun ownsEvent() = !closed && engine === owner && container.stateFlow.value.connectionStatus != ConnectionStatus.DISCONNECTED
        if (!ownsEvent()) return
        when (event) {
            ConnectionEvent.Reconnected -> intent {
                if (!ownsEvent() || !owner.isConnected) return@intent
                if (sessionBackgrounded) {
                    deferredConnectionEvent = owner to event
                    return@intent
                }
                autoReconnectJob?.cancel()
                autoReconnectJob = null
                reconnectGeneration++
                automaticConnectOwner = null
                autoReconnectAttempts = 0
                lastAutoReconnectMessage = null
                lastAutoReconnectConfig = null
                resetVideoStallWatch(armNow = true)
                reduce { state.copy(connectionStatus = ConnectionStatus.CONNECTED, errorMessage = null) }
            }

            ConnectionEvent.ConnectionLost -> intent {
                if (!ownsEvent()) return@intent
                if (sessionBackgrounded) {
                    deferredConnectionEvent = owner to event
                    return@intent
                }
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.RECONNECTING,
                        errorMessage = "Connection interrupted. Check your connection and try again.",
                        fileTransfers = interruptFileTransfers(state.fileTransfers),
                    )
                }
                scheduleAutoReconnect("Connection interrupted")
            }

            is ConnectionEvent.Reconnecting -> intent {
                if (!ownsEvent()) return@intent
                if (sessionBackgrounded) {
                    deferredConnectionEvent = owner to event
                    return@intent
                }
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.RECONNECTING,
                        fileTransfers = interruptFileTransfers(state.fileTransfers),
                        errorMessage =
                        SessionLifecyclePolicy.reconnectingStatusMessage(
                            event.attempt - 1,
                            SessionLifecyclePolicy.nextReconnectDelayMs(event.attempt - 1) ?: 0L,
                        ),
                    )
                }
            }

            is ConnectionEvent.UnrecoverableError -> intent {
                if (!ownsEvent()) return@intent
                autoReconnectJob?.cancel()
                autoReconnectJob = null
                reconnectGeneration++
                automaticConnectOwner = null
                lastAutoReconnectMessage = null
                lastAutoReconnectConfig = null
                if (sessionBackgrounded) {
                    deferredConnectionEvent = owner to event
                    return@intent
                }
                val message = classifyConnectionError(event.cause)
                interactionLogger.state(
                    "screen.session",
                    "connection_status",
                    mapOf("status" to ConnectionStatus.ERROR.name, "error" to message),
                )
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        errorMessage = message,
                        fileTransfers = interruptFileTransfers(state.fileTransfers),
                    )
                }
                postSideEffect(SessionSideEffect.ShowToast(message))
            }
        }
    }

    private fun scheduleAutoReconnect(message: String, resumeImmediately: Boolean = false) {
        if (connectionAttemptState.value.terminalOutcome != null) return
        // Cancel-and-replace: a second transient failure while a chain waits
        // restarts one backoff instead of racing two chains.
        autoReconnectJob?.cancel()
        lastAutoReconnectMessage = message
        if (closed || sessionBackgrounded) return
        // Cancelling a coroutine cannot recall an already queued Orbit intent.
        // Every replacement chain therefore gets its own admission generation.
        val generation = ++reconnectGeneration
        autoReconnectJob =
            scope.launch {
                if (closed || sessionBackgrounded) return@launch
                val config = configRepository.getConfig()
                if (closed || sessionBackgrounded || reconnectGeneration != generation) return@launch
                val attempt = autoReconnectAttempts
                lastAutoReconnectConfig = config
                lastAutoReconnectMessage = message
                // Pre-delay consult: config/transient gate + attempt-budget exhaustion.
                when (
                    SessionLifecyclePolicy.autoReconnectDecision(
                        attemptIndex = attempt,
                        config = config,
                        message = message,
                        currentStatus = ConnectionStatus.RECONNECTING,
                    )
                ) {
                    AutoReconnectDecision.SKIP -> {
                        intent {
                            if (closed || sessionBackgrounded || reconnectGeneration != generation) return@intent
                            if (state.connectionStatus != ConnectionStatus.RECONNECTING) return@intent
                            reduce {
                                if (closed ||
                                    sessionBackgrounded ||
                                    reconnectGeneration != generation ||
                                    state.connectionStatus != ConnectionStatus.RECONNECTING
                                ) {
                                    state
                                } else {
                                    state.copy(connectionStatus = ConnectionStatus.ERROR, errorMessage = state.errorMessage ?: message)
                                }
                            }
                        }
                        return@launch
                    }
                    AutoReconnectDecision.EXHAUSTED -> {
                        intent {
                            if (closed || sessionBackgrounded || reconnectGeneration != generation) return@intent
                            reduce {
                                state.copy(
                                    connectionStatus = ConnectionStatus.ERROR,
                                    errorMessage = exhaustedReconnectMessage(),
                                )
                            }
                            postSideEffect(
                                SessionSideEffect.ShowToast(
                                    "Couldn’t reconnect after ${SessionLifecyclePolicy.MAX_AUTO_RECONNECT_ATTEMPTS} tries",
                                ),
                            )
                        }
                        return@launch
                    }
                    AutoReconnectDecision.WAIT -> Unit
                }
                val delayMs = if (resumeImmediately) 0L else SessionLifecyclePolicy.nextReconnectDelayMs(attempt) ?: return@launch
                intent {
                    if (closed || sessionBackgrounded || reconnectGeneration != generation) return@intent
                    beginAutoReconnectAttempt(attempt, delayMs, generation)
                }.join()
                if (closed || sessionBackgrounded || reconnectGeneration != generation) return@launch
                kotlinx.coroutines.delay(delayMs)
                if (closed || sessionBackgrounded || reconnectGeneration != generation) return@launch
                if (autoReconnectJob === kotlinx.coroutines.currentCoroutineContext()[Job]) autoReconnectJob = null
                // The engine teardown + reconnect below must run as an intent: Orbit
                // serializes intents on its event loop, so this cannot interleave with
                // connect/retryConnect/disconnect mutating [engine] concurrently.
                completeAutoReconnect(attempt, generation)
            }
    }

    private fun exhaustedReconnectMessage(): String = "Couldn’t reconnect after " +
        "${SessionLifecyclePolicy.MAX_AUTO_RECONNECT_ATTEMPTS} tries. Tap Retry."

    /** Runs inside an intent — single-writer alongside the other connection intents. */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.beginAutoReconnectAttempt(
        attempt: Int,
        delayMs: Long,
        generation: Long,
    ) {
        stopAdaptiveQuality()
        framePublication.retire { frameSink.value = null }
        clearCollaboratorCursors()
        lastFramePresets = null
        lastFrameViewport = null
        // The old stream's frame clock is meaningless for the attempt ahead.
        resetVideoStallWatch(armNow = false)
        if (closed || sessionBackgrounded || reconnectGeneration != generation) return
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.RECONNECTING,
                errorMessage = SessionLifecyclePolicy.reconnectingStatusMessage(attempt, delayMs),
            )
        }
    }

    /**
     * The post-delay half of the auto-reconnect chain, collapsed into ONE intent:
     * every input is re-read inside the intent, so a disconnect()/close() that
     * landed during the backoff — or while this intent sat queued behind it —
     * shows up as [reconnectGeneration] having moved or the live status having
     * left RECONNECTING, and aborts instead of resurrecting the session.
     */
    private fun completeAutoReconnect(attempt: Int, generation: Long) = intent {
        if (closed || sessionBackgrounded || connectionAttemptState.value.terminalOutcome != null) return@intent
        if (reconnectGeneration != generation) return@intent
        if (autoReconnectAttempts != attempt) return@intent
        val profile = lastProfile ?: return@intent
        // Post-delay consult of the same policy decision point: the user-cancel
        // bail (status left RECONNECTING) can only be evaluated once the wait
        // has elapsed, so re-consult with the live state read here.
        if (SessionLifecyclePolicy.autoReconnectDecision(
                attemptIndex = attempt,
                config = lastAutoReconnectConfig ?: return@intent,
                message = lastAutoReconnectMessage ?: state.errorMessage.orEmpty(),
                currentStatus = state.connectionStatus,
            ) == AutoReconnectDecision.SKIP
        ) {
            autoReconnectAttempts = 0
            return@intent
        }
        engineObserver.stopObserving()
        remoteCursorSink.value = null
        val previousEngine = engine
        engine = null
        if (previousEngine != null) {
            // Native teardown off the intent loop; the engine field is nulled
            // above, so no later intent can act on the old engine.
            teardownScope.launch { runCatching { disposeProtocolEngine(previousEngine) } }
        }
        val owner = AutomaticReconnectOwner(generation, attempt)
        automaticConnectOwner = owner
        trackConnectJob(connectInternal(state.hostId, profile, allowFromDisconnected = true, automaticOwner = owner))
    }

    private fun isVncAuthFailure(error: Throwable): Boolean {
        // Only positively auth-classified failures re-prompt for credentials.
        // Bare transport classifications (FfiException "ConnectionFailed", a
        // plain "connection failed") stay transient and go to auto-reconnect.
        return RustBridgeErrorMapping.classify(error) is ConnectionFailureKind.Auth
    }

    /** Where to ask, for the computer that turned out not to be paired. */
    private var accessAddress: String? = null
    private var pendingAccess: com.lumina.engine.access.PendingComputerAccess? = null

    /** True when the unpaired computer can be asked from here. */
    val canAskToConnect: Boolean get() = accessAddress != null

    /**
     * "Ask to connect": the computer's person sees this device's name and its security code,
     * and allows or declines. Allowing pairs the device exactly like scanning its code.
     */
    fun askToConnect() = intent {
        val address = accessAddress ?: return@intent
        val hostName = state.hostDisplayName.ifBlank { "the computer" }
        reduce { state.copy(accessAsk = AccessAskUi(hostName = hostName)) }
        val pending = try {
            com.lumina.engine.access.askComputerAccess(address, com.lumina.engine.platform.thisDeviceName())
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            reduce { state.copy(accessAsk = AccessAskUi(hostName, error = error.message ?: "Couldn’t reach $hostName.")) }
            return@intent
        }
        pendingAccess = pending
        reduce { state.copy(accessAsk = state.accessAsk?.copy(code = com.lumina.ui.components.home.formatFingerprint(pending.fingerprintHex))) }
        val answer = try {
            pending.answer()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            pending.cancel()
            throw cancelled
        } catch (error: Exception) {
            if (pendingAccess === pending) {
                reduce { state.copy(accessAsk = state.accessAsk?.copy(error = error.message ?: "No answer from $hostName.")) }
            }
            return@intent
        } finally {
            if (pendingAccess === pending) pendingAccess = null
        }
        println("LUMINADEBUG ask answer granted=${answer.granted} accessAsk=${state.accessAsk != null} host=${answer.hostName} addr=${answer.address}")
        if (state.accessAsk == null) return@intent
        val link = answer.pairingLink()
        if (!answer.granted || link == null) {
            reduce { state.copy(accessAsk = state.accessAsk?.copy(error = answer.message ?: "Not allowed on $hostName.")) }
            return@intent
        }
        val pairing = org.koin.mp.KoinPlatform.getKoin().get<com.lumina.connectivity.pairing.PairingImportCoordinator>()
        pairing.importPairing(link).fold(
            onSuccess = { host ->
                println("LUMINADEBUG ask imported host=${host.id} state.hostId=${state.hostId}")
                accessAddress = null
                reduce { state.copy(accessAsk = null, errorMessage = null) }
                postSideEffect(SessionSideEffect.ShowToast("$hostName let you in"))
                connect(host.id)
            },
            onFailure = { error ->
                println("LUMINADEBUG ask import failed $error")
                reduce { state.copy(accessAsk = state.accessAsk?.copy(error = error.message ?: "Allowed, but this device couldn’t save the pairing.")) }
            },
        )
    }

    /** Withdraws the question; the computer's prompt goes away. */
    fun cancelAskToConnect() = intent {
        pendingAccess?.cancel()
        pendingAccess = null
        reduce { state.copy(accessAsk = null) }
    }

    fun retryConnect(): Job {
        retireConnectionAttempt()
        reconnectGeneration++
        automaticConnectOwner = null
        deferredConnectionEvent = null
        lastAutoReconnectMessage = null
        lastAutoReconnectConfig = null
        adaptiveQualityDelivery?.retire()
        return intent {
            stopAdaptiveQuality()
            performanceComparison.stop()
            autoReconnectJob?.cancel()
            autoReconnectJob = null
            autoReconnectAttempts = 0
            val hostId = state.hostId
            val profile = lastProfile ?: return@intent
            engineObserver.stopObserving()
            remoteCursorSink.value = null
            val previousEngine = engine
            engine = null
            framePublication.retire { frameSink.value = null }
            clearCollaboratorCursors()
            lastFramePresets = null
            lastFrameViewport = null
            resetVideoStallWatch(armNow = false)
            reduce {
                state.copy(
                    connectionStatus = if (state.connectionStatus ==
                        ConnectionStatus.DISCONNECTED
                    ) {
                        ConnectionStatus.DISCONNECTED
                    } else {
                        ConnectionStatus.RECONNECTING
                    },
                    errorMessage = null,
                )
            }
            if (previousEngine != null) {
                // Native teardown off the intent loop; the engine field is nulled
                // above, so no later intent can act on the old engine.
                teardownScope.launch { runCatching { disposeProtocolEngine(previousEngine) } }
            }
            trackConnectJob(connectInternal(hostId, profile, companionMode = companionSession, allowFromDisconnected = true))
        }
    }

    fun disconnect(): Job {
        adaptiveQualityDelivery?.retire()
        // Cancel before enqueueing cleanup; Orbit serializes intents, so doing
        // this only inside the cleanup intent would allow a slow negotiate to
        // keep running and potentially open a late engine.
        activeConnectJob?.cancel()
        activeConnectJob = null
        // Invalidate any auto-reconnect chain whose completing intent already
        // sits in the serialized queue: cancelling its job cannot recall it.
        retireConnectionAttempt()
        reconnectGeneration++
        automaticConnectOwner = null
        deferredConnectionEvent = null
        lastAutoReconnectMessage = null
        lastAutoReconnectConfig = null
        return intent {
            stopAdaptiveQuality()
            performanceComparison.stop()
            // A second back press must not run a second cleanup pass or emit a
            // second Disconnected side effect.
            if (state.connectionStatus == ConnectionStatus.DISCONNECTED && engine == null) {
                return@intent
            }
            val hostId = state.hostId
            val frame = frameSink.value
            framePublication.retire { frameSink.value = null }
            clearCollaboratorCursors()
            lastFramePresets = null
            lastFrameViewport = null
            resetVideoStallWatch(armNow = false)
            interactionLogger.action("screen.session", "session.disconnect", mapOf("host_id" to hostId))
            sunshineOrchestrator.stopForDisconnect()
            autoReconnectJob?.cancel()
            autoReconnectJob = null
            autoReconnectAttempts = 0
            engineObserver.stopObserving()
            remoteCursorSink.value = null
            val wasRecording = sessionMedia.sessionRecordingActive
            val engineToTeardown = engine
            engine = null
            _adaptiveQualityLevel.value = AdaptiveQualityLevel.EXCELLENT
            reduce {
                state.copy(
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    viewportPresetBarVisible = false,
                    clipboardSyncActive = false,
                    clipboardPreview = null,
                    fileTransfers = interruptFileTransfers(state.fileTransfers),
                    audioEnabled = false,
                    recordingEnabled = false,
                    adaptiveQualityActive = false,
                )
            }
            if (hostId.isNotBlank() && frame != null) {
                scope.launch {
                    hostPreviewStore.saveFromFrame(hostId, frame)
                }
            }
            interactionLogger.clearSessionContext()
            postSideEffect(SessionSideEffect.Disconnected)
            if (wasRecording || engineToTeardown != null) {
                // Blocking native teardown off the intent loop. The engine
                // field is nulled above, so no later intent can act on the old
                // engine; recording toasts are posted from the teardown lane.
                teardownScope.launch {
                    if (wasRecording) {
                        val stop = runCatching { sessionMedia.stopRecording() }.getOrNull()
                        val exported = stop?.exportedPath
                        val saved = stop?.path
                        if (exported != null) {
                            intent { postSideEffect(SessionSideEffect.ShowToast("Session exported to $exported")) }
                        } else if (saved != null) {
                            intent { postSideEffect(SessionSideEffect.ShowToast("Session saved to $saved")) }
                        }
                    }
                    runCatching { sessionMedia.stopAll(engineToTeardown) }
                    runCatching { disposeProtocolEngine(engineToTeardown) }
                }
            }
        }
    }

    /**
     * Composition lifecycle cleanup. Unlike [disconnect], this does not emit a
     * navigation side effect; it closes native/session resources and then
     * cancels every collector owned by this factory-scoped model.
     *
     * Runs on the composition (Main) thread while intents run on Orbit's event
     * loop, so the engine snapshot is taken inside an intent first: intents are
     * serialized, meaning once this cleanup intent has drained no in-flight or
     * queued intent can assign [engine] afterwards, and [closed] makes later
     * reconnect paths no-op. The snapshot intent is awaited asynchronously on
     * the teardown lane — Main never blocks — and [lifecycleJob] is cancelled
     * after the capture but before teardown, so the teardown below still runs
     * to completion outside the cancelled tree. Emergency closure never
     * blocks on the literal input dispatcher's exclusive transaction: close
     * and the teardown lane do not acquire that boundary — cancelling
     * [lifecycleJob] promptly cancels a dispatch parked mid-delivery, whose
     * uncommitted batch leaves the ledger untouched while the backend's own
     * teardown raises whatever it still holds.
     */
    fun close() {
        if (closed) return
        closed = true
        retireConnectionAttempt()
        stopAdaptiveQuality()
        framePublication.retire()
        activeConnectJob?.cancel()
        activeConnectJob = null
        sunshineOrchestrator.close()
        teardownScope.launch {
            performanceComparison.stop()
            var snapshot: ProtocolEngine? = null
            val captured =
                withTimeoutOrNull(2_000) {
                    intent {
                        if (!closed) return@intent
                        engineObserver.stopObserving()
                        remoteCursorSink.value = null
                        autoReconnectJob?.cancel()
                        autoReconnectJob = null
                        adaptiveQualityLevelJob?.cancel()
                        adaptiveQualityLevelJob = null
                        snapshot = engine
                        engine = null
                    }.join()
                    true
                } == true
            if (!captured) println("engine teardown snapshot timed out")
            lifecycleJob.cancel()
            runCatching { sessionMedia.stopAll(snapshot) }
            runCatching { disposeProtocolEngine(snapshot) }
            sessionMedia.close()
        }
    }

    fun toggleViewportPresetBar() = viewportController.toggleViewportPresetBar()

    fun selectViewportPreset(presetId: String) = viewportController.selectViewportPreset(presetId)

    fun cycleViewportPreset() = viewportController.cycleViewportPreset()

    fun toggleToolbar() = intent {
        reduce { state.copy(toolbarVisible = !state.toolbarVisible) }
    }

    fun performPowerAction(action: PowerAction) = featureController.performPowerAction(action)

    fun toggleCollaboration() = featureController.toggleCollaboration()

    fun toggleAudio() = featureController.toggleAudio()

    fun toggleRecording() = featureController.toggleRecording()

    fun sendRemoteSpecialKey(key: RemoteSpecialKey) = intent {
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendSpecialKey(engine, key, state.isVncSession, state.permissions)
    }

    fun sendRemoteKey(keyCode: Int) = intent {
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendKeyCode(engine, keyCode, state.isVncSession, state.permissions)
    }

    fun sendRemoteKeyDown(keyCode: Int, nowMs: Long = sessionInput.nowMs()) = intent {
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendKeyDown(engine, keyCode, nowMs, state.permissions)
    }

    fun sendRemoteKeyUp(keyCode: Int) = intent {
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendKeyUp(engine, keyCode, state.permissions)
    }

    fun pollRemoteKeyRepeat(nowMs: Long = sessionInput.nowMs()) = intent {
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.pollKeyRepeat(engine, nowMs, state.permissions)
    }

    fun flushRemoteModifiers() = intent {
        sessionInput.flushModifiers(engine)
    }

    fun sendImeCommit(text: String) = intent {
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode || text.isEmpty()) {
            return@intent
        }
        sessionInput.sendImeCommit(engine, text, state.permissions)
    }

    fun reportCursor(x: Float, y: Float, active: Boolean) = intent {
        if (!state.collaborationEnabled) return@intent
        sessionMedia.sendCollabCursor(engine, x, y, active)
    }

    fun toggleWatchOnlyMode() = featureController.toggleWatchOnlyMode()

    /**
     * Toggle a single flag on the viewer-side permission profile (Settings).
     * Watch-only is owned by [toggleWatchOnlyMode]; while active the fine-grained
     * toggles are disabled in the UI.
     */
    fun updatePermission(transform: (SessionPermissions) -> SessionPermissions) = intent {
        if (state.browserScreenViewOnly) return@intent
        reduce { state.copy(permissions = transform(state.permissions)) }
    }

    /** Send whiteboard/annotation strokes to the host (see [SessionFeatureController]). */
    fun sendWhiteboard(pathsJson: String) = featureController.sendWhiteboard(pathsJson)

    /** Toggle the transparent annotation overlay over the stream. */
    fun toggleAnnotationMode() = featureController.toggleAnnotationMode()

    // ── Chat ───────────────────────────────────────────────────────────────────
    fun toggleChat() = chatController.toggleChat()

    suspend fun sendChatMessage(text: String): Boolean = chatController.sendChatMessage(text)

    // ── Screenshot ──────────────────────────────────────────────────────────────
    fun takeScreenshot(copyToClipboard: Boolean = false) = featureController.takeScreenshot(copyToClipboard)

    /** Saves the current decoded Sunshine surface without capturing app chrome. */
    fun takeSunshineScreenshot(copyToClipboard: Boolean = false) = sunshineOrchestrator.takeSunshineScreenshot(copyToClipboard)

    // ── Switch sides ────────────────────────────────────────────────────────────
    fun switchSides() = featureController.switchSides()

    // ── Session transfer ───────────────────────────────────────────────────────
    fun transferSession(targetDeviceId: String, message: String?) = featureController.transferSession(targetDeviceId, message)

    // ── VPN tunnel ──────────────────────────────────────────────────────────────
    fun toggleVpn() = featureController.toggleVpn()

    // ── Reverse scroll ──────────────────────────────────────────────────────────
    fun toggleReverseScroll() = featureController.toggleReverseScroll()

    // ── TCP tunnels ─────────────────────────────────────────────────────────────
    fun toggleTunnelSheet() = tunnelController.toggleTunnelSheet()

    fun refreshTunnels() = tunnelController.refreshTunnels()

    fun openTunnel(localPort: Int) = tunnelController.openTunnel(localPort)

    fun closeTunnel(tunnelId: String) = tunnelController.closeTunnel(tunnelId)

    fun sendRemoteInput(event: InputEvent) = intent {
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendEvent(engine, event, state.permissions)
    }

    fun toggleCompanionDeck() = intent {
        if (state.browserScreenViewOnly) return@intent
        val willOpen = !state.companionDeckVisible
        reduce { state.copy(companionDeckVisible = !state.companionDeckVisible) }
        if (willOpen) refreshDesktopCompanion()
    }

    fun openCompanionDeck() = intent {
        if (state.browserScreenViewOnly) return@intent
        reduce { state.copy(companionDeckVisible = true) }
        refreshDesktopCompanion()
    }

    fun toggleCompanionFavorite(favorite: CompanionFavorite) = intent {
        val hostId = state.hostId
        if (hostId.isBlank()) return@intent
        try {
            configRepository.updateConfig { config ->
                config.copy(viewer = config.viewer.toggleCompanionFavorite(hostId, favorite))
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t save favorites. Try again."))
        }
    }

    fun moveCompanionFavorite(favoriteKey: String, delta: Int) = intent {
        val hostId = state.hostId
        if (hostId.isBlank()) return@intent
        try {
            configRepository.updateConfig { config ->
                config.copy(viewer = config.viewer.moveCompanionFavorite(hostId, favoriteKey, delta))
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t reorder the deck. Try again."))
        }
    }

    fun setCompanionDeckLayout(layout: CompanionDeckLayout) = intent {
        val hostId = state.hostId
        if (hostId.isBlank()) return@intent
        try {
            configRepository.updateConfig { config ->
                config.copy(viewer = config.viewer.setCompanionDeckLayout(hostId, layout))
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t save the deck layout. Try again."))
        }
    }

    fun closeCompanionDeck() = intent {
        reduce { state.copy(companionDeckVisible = false) }
    }

    private val companionRequests = CompanionRequestGate()
    private var companionActionSequence = 0L

    fun undoDesktopMove() = intent {
        state.companionFeedback?.validUndo(state.companionSnapshot)?.let { invokeDesktopAction(it) }
    }

    fun refreshDesktopCompanion() = intent {
        if (state.browserScreenViewOnly) return@intent
        val activeEngine = engine ?: return@intent
        val hostId = state.hostId
        fun isCurrent() = engine === activeEngine &&
            state.hostId == hostId &&
            state.connectionStatus == ConnectionStatus.CONNECTED
        if (!isCurrent()) return@intent
        companionRequests.refresh {
            if (!isCurrent()) return@refresh
            reduce { if (isCurrent()) state.copy(companionLoading = true) else state }
            try {
                val result = activeEngine.fetchDesktopCompanion()
                if (!isCurrent()) return@refresh
                result.onSuccess { snapshot ->
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companionSnapshot = snapshot.withNotificationContentConsent(state.notificationContentEnabled),
                                companionErrorMessage = null,
                            )
                        } else {
                            state
                        }
                    }
                }.onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    val message = error.message ?: "Desktop companion is unavailable."
                    val config = configRepository.getConfig()
                    val shouldReconnect =
                        isCurrent() &&
                            companionSession &&
                            config.app.autoReconnectSessions &&
                            sessionConnect.isTransientDisconnect(message) &&
                            autoReconnectJob?.isActive != true
                    if (shouldReconnect) {
                        // A companion request timeout usually means the control
                        // stream died while the media session still looked alive.
                        // Re-enter the normal reconnect path so a restarted host
                        // can recover without leaving the deck permanently disabled.
                        val connectionMessage = classifyConnectionError(error)
                        reduce {
                            if (isCurrent()) {
                                state.copy(
                                    connectionStatus = ConnectionStatus.RECONNECTING,
                                    errorMessage = connectionMessage,
                                    companionErrorMessage = null,
                                    companionLoading = false,
                                )
                            } else {
                                state
                            }
                        }
                        if (engine === activeEngine && state.hostId == hostId && state.connectionStatus == ConnectionStatus.RECONNECTING) {
                            scheduleAutoReconnect(connectionMessage)
                        }
                    } else {
                        val shown = com.lumina.ui.viewmodel.session.friendlyCompanionError(message)
                        reduce { if (isCurrent()) state.copy(companionErrorMessage = shown) else state }
                    }
                }
            } finally {
                reduce { if (isCurrent()) state.copy(companionLoading = false) else state }
            }
        }
    }

    /** Decorative reads stay outside Orbit's action feedback and control queue. */
    fun companionIconLoader(): (suspend (List<String>) -> Result<List<com.lumina.engine.protocol.DesktopCompanionAsset>>)? {
        val active = engine ?: return null
        val generation = active.sessionGeneration
        fun current() = engine === active && active.isConnected && active.sessionGeneration == generation
        return { hashes ->
            if (!current()) {
                Result.failure(com.lumina.engine.protocol.UnavailableProtocolOperation("The session connection is unavailable."))
            } else {
                val result = active.loadCompanionIcons(hashes)
                if (current()) {
                    result
                } else {
                    Result.failure(
                        com.lumina.engine.protocol.UnavailableProtocolOperation("The session connection is unavailable."),
                    )
                }
            }
        }
    }

    fun invokeDesktopAction(action: DesktopCompanionAction) = intent {
        val activeEngine = engine ?: return@intent
        val hostId = state.hostId
        fun isCurrent() = engine === activeEngine &&
            state.hostId == hostId &&
            state.connectionStatus == ConnectionStatus.CONNECTED
        fun canInvoke() =
            isCurrent() && !state.watchOnlyMode && state.companionErrorMessage == null && state.companionSnapshot?.supported == true
        if (!canInvoke()) return@intent
        val sequence = ++companionActionSequence
        reduce { state.copy(companionFeedback = CompanionActionFeedback("Waiting for desktop…")) }
        // Orbit intents can overlap at suspension points. Wait for an in-flight
        // snapshot instead of silently discarding a tap on an enabled control.
        companionRequests.action {
            if (!canInvoke()) {
                reduce {
                    if (isCurrent() &&
                        sequence == companionActionSequence
                    ) {
                        state.copy(companionFeedback = CompanionActionFeedback("Action cancelled"))
                    } else {
                        state
                    }
                }
                return@action
            }
            val before = state.companionSnapshot
            // Every mutating action is scoped to the exact desktop snapshot the
            // user acted on. The host can then reject a stale target instead of
            // applying a gesture to a replacement window/workspace.
            val scoped = when {
                action.revisionToken != null -> action
                action.type in com.lumina.ui.viewmodel.session.ADDRESS_CHECKED_ACTIONS -> action
                else -> action.scopedTo(before ?: return@action)
            }
            val request = scoped.copy(actionId = action.actionId ?: "ui-action-$sequence")
            reduce {
                if (isCurrent()) {
                    state.copy(
                        companionLoading = true,
                        companionFeedback = if (sequence ==
                            companionActionSequence
                        ) {
                            CompanionActionFeedback("Sending…")
                        } else {
                            state.companionFeedback
                        },
                    )
                } else {
                    state
                }
            }
            try {
                val result = activeEngine.invokeDesktopAction(request)
                if (!isCurrent()) return@action
                result.onSuccess { snapshot ->
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companionSnapshot = snapshot.withNotificationContentConsent(state.notificationContentEnabled),
                                companionErrorMessage = null,
                                companionFeedback = if (sequence ==
                                    companionActionSequence
                                ) {
                                    companionActionFeedback(request, before, snapshot)
                                } else {
                                    state.companionFeedback
                                },
                            )
                        } else {
                            state
                        }
                    }
                }.onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    val failure = companionActionFailure(request, error, activeEngine.isConnected)
                    // A stale refusal means our picture of the desktop is behind: catch up now,
                    // so the very next try works without the person having to do anything else.
                    if (error.isStaleDesktop()) refreshDesktopCompanion()
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companionErrorMessage = failure.availabilityError ?: state.companionErrorMessage,
                                companionFeedback = if (sequence ==
                                    companionActionSequence
                                ) {
                                    failure.feedback
                                } else {
                                    state.companionFeedback
                                },
                            )
                        } else {
                            state
                        }
                    }
                }
            } finally {
                reduce { if (isCurrent()) state.copy(companionLoading = false) else state }
            }
        }
    }

    private var companionTextSequence = 0L

    /**
     * Submit composed remote text through the session-owned pending bookkeeping
     * (N03): the recovery record is RESERVED before the send — one atomic
     * check-and-reserve step inside a single serialized intent — and the
     * delivery result then transitions it. The companion route (`paste_text`)
     * is acknowledged by the host's operation-id echo; the literal route has
     * no application-level acknowledgment and stays sent-quiet — never shown
     * as a failure.
     *
     * The submission contract is reject-first and asynchronous: [onDecided]
     * receives null exactly once the record is RESERVED (the caller may clear
     * its draft then, and not before), or the actionable reason when NOTHING
     * was sent or recorded and the draft must survive. Every state-dependent
     * check — input permission, route limits (companion wire limit, literal
     * batch limit), destination binding, delivery-history capacity — runs
     * inside that one intent, so two racing submissions can never both pass
     * the capacity check and steal each other's slot, and a rejection never
     * clears the draft.
     */
    fun submitSessionText(target: String, text: String, onDecided: (String?) -> Unit) {
        if (text.isEmpty()) {
            onDecided(null)
            return
        }
        if (target.isBlank()) {
            onDecided("No destination window is focused.")
            return
        }
        intent {
            if (!state.permissions.allowsInput()) {
                onDecided("Typing is not allowed in this session right now.")
                return@intent
            }
            val companionRoute = companionTextRouteAvailableIn(state)
            val limitReason = if (companionRoute) companionTextLimitReason(text) else literalTextLimitReason(text)
            if (limitReason != null) {
                onDecided(limitReason)
                return@intent
            }
            // Bind the paste to the focused-window identity the composer keyed
            // this draft by, so the host can refuse a stale destination instead
            // of delivering into whatever gained focus meanwhile. When the
            // composer target names a companion window that is NOT the focused
            // one anymore, REFUSE before accepting — never silently downgrade
            // a bound draft to an unbound paste. (The "desktop" target was
            // never bound to a window; it keeps the unbound behavior.)
            val snapshot = state.companionSnapshot
            val focusedAddress = snapshot?.windows?.firstOrNull { it.focused }?.address
            val expectedTarget = focusedAddress?.takeIf { it == target }
            val expectedGeneration = expectedTarget?.let { snapshot.generation.takeIf { generation -> generation > 0 } }
            if (companionRoute && expectedTarget == null && target != DESKTOP_COMPOSER_TARGET) {
                onDecided(staleDestinationReason(focusedAddress))
                return@intent
            }
            // One atomic check-and-reserve inside this serialized intent: the
            // recovery slot exists BEFORE anything is sent and before the
            // composer is told it may clear the draft.
            val opId = "text-${++companionTextSequence}"
            val reservation = SessionTextSubmission(
                opId,
                text,
                if (companionRoute) SessionTextRoute.COMPANION else SessionTextRoute.LITERAL,
                SessionTextDeliveryState.Sending,
                expectedTarget,
                expectedGeneration,
            )
            when (val reserved = reserveTextSubmission(state.companionTextSubmissions, target, reservation)) {
                is TextSubmissionReservation.Refused -> onDecided(reserved.reason)
                is TextSubmissionReservation.Reserved -> {
                    reduce { state.copy(companionTextSubmissions = reserved.records) }
                    onDecided(null)
                    if (companionRoute) {
                        deliverCompanionText(target, text, opId, expectedTarget, expectedGeneration)
                    } else {
                        deliverLiteralText(target, text, opId)
                    }
                }
            }
        }
    }

    /**
     * Retry/Send-again re-submits the recorded text with a NEW operation id,
     * bound to the record's CAPTURED destination identity — never silently
     * retargeted to the current focus. A record that was companion-target-
     * bound REFUSES when the companion route is unavailable (the destination
     * cannot be verified over the literal path, which would type into
     * whatever is focused NOW); "send to the focused window" is a separate
     * explicit action. Every refusal reports its reason through [onDecided]
     * and keeps the record untouched; a capacity refusal keeps it too, since
     * the replacement is reserved in the same serialized step that dismisses
     * the old record.
     */
    fun retrySessionText(target: String, opId: String, onDecided: (String?) -> Unit) {
        intent {
            val record = state.companionTextSubmissions[target]?.firstOrNull { it.opId == opId }
            if (record == null) {
                onDecided("That message is no longer in the delivery history.")
                return@intent
            }
            if (!state.permissions.allowsInput()) {
                onDecided("Typing is not allowed in this session right now.")
                return@intent
            }
            val companionRoute = companionTextRouteAvailableIn(state)
            val overCompanion = record.route == SessionTextRoute.COMPANION && companionRoute
            val rejection = when {
                record.route == SessionTextRoute.COMPANION && record.expectedTarget != null && !companionRoute ->
                    COMPANION_RETRY_ROUTE_UNAVAILABLE_REASON

                overCompanion -> companionTextLimitReason(record.text)
                else -> literalTextLimitReason(record.text)
            }
            if (rejection != null) {
                onDecided(rejection)
                return@intent
            }
            // The retry replaces its own record: dismissal, strict capacity
            // check and reservation happen inside this one serialized intent.
            val newOpId = "text-${++companionTextSequence}"
            val replacement = if (overCompanion) {
                record.copy(opId = newOpId, state = SessionTextDeliveryState.Sending)
            } else {
                SessionTextSubmission(newOpId, record.text, SessionTextRoute.LITERAL, SessionTextDeliveryState.Sending)
            }
            val afterRemoval = dismissTextSubmission(state.companionTextSubmissions, target, opId)
            when (val reserved = reserveTextSubmission(afterRemoval, target, replacement)) {
                is TextSubmissionReservation.Refused -> onDecided(reserved.reason)
                is TextSubmissionReservation.Reserved -> {
                    reduce { state.copy(companionTextSubmissions = reserved.records) }
                    onDecided(null)
                    if (overCompanion) {
                        deliverCompanionText(target, record.text, newOpId, record.expectedTarget, record.expectedGeneration)
                    } else {
                        deliverLiteralText(target, record.text, newOpId)
                    }
                }
            }
        }
    }

    /**
     * The EXPLICIT unbound opt-in: send one record's text into whatever is
     * focused NOW, as a NEW unbound literal submission that replaces the
     * record it was launched from. Retry never takes this path implicitly —
     * a companion-bound record keeps its destination guarantee and refuses
     * instead — so this is the only way a captured destination is traded for
     * the current one, and the UI labels the action with that destination.
     */
    fun sendSessionTextToCurrentFocus(target: String, opId: String, onDecided: (String?) -> Unit) {
        intent {
            val record = state.companionTextSubmissions[target]?.firstOrNull { it.opId == opId }
            if (record == null) {
                onDecided("That message is no longer in the delivery history.")
                return@intent
            }
            val rejection = when {
                !state.permissions.allowsInput() -> "Typing is not allowed in this session right now."
                else -> literalTextLimitReason(record.text)
            }
            if (rejection != null) {
                onDecided(rejection)
                return@intent
            }
            val newOpId = "text-${++companionTextSequence}"
            val replacement = SessionTextSubmission(
                newOpId,
                record.text,
                SessionTextRoute.LITERAL,
                SessionTextDeliveryState.Sending,
            )
            val afterRemoval = dismissTextSubmission(state.companionTextSubmissions, target, opId)
            when (val reserved = reserveTextSubmission(afterRemoval, target, replacement)) {
                is TextSubmissionReservation.Refused -> onDecided(reserved.reason)
                is TextSubmissionReservation.Reserved -> {
                    reduce { state.copy(companionTextSubmissions = reserved.records) }
                    onDecided(null)
                    deliverLiteralText(target, record.text, newOpId)
                }
            }
        }
    }

    /** Removes one submission record — Edit pulls its text back into the draft first. */
    fun dismissSessionText(target: String, opId: String) = intent {
        reduce {
            state.copy(
                companionTextSubmissions = dismissTextSubmission(state.companionTextSubmissions, target, opId),
                // Remembered (bounded) so a settle racing this dismissal can
                // never resurrect what the user deliberately removed.
                dismissedTextOpIds = (state.dismissedTextOpIds + opId).toList().takeLast(32).toSet(),
            )
        }
    }

    private fun companionTextRouteAvailableIn(state: SessionUiState): Boolean = state.connectionStatus == ConnectionStatus.CONNECTED &&
        !state.watchOnlyMode &&
        state.companionErrorMessage == null &&
        state.companionSnapshot?.supported == true &&
        "paste_text" in state.companionSnapshot.capabilities

    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.deliverCompanionText(
        target: String,
        text: String,
        opId: String,
        expectedTarget: String?,
        expectedGeneration: Long?,
    ) {
        val activeEngine = engine ?: run {
            // The slot is already reserved: settle it honestly as failed.
            failTextDelivery(target, opId, "The session is not connected.")
            return
        }
        fun isCurrent() = engine === activeEngine && state.connectionStatus == ConnectionStatus.CONNECTED
        // In-flight (reserved by the caller) before the send: the correlated
        // host response settles it as Delivered (op-id echo), quiet-sent, or Failed.
        companionRequests.action {
            if (!isCurrent()) {
                // The session changed under the reserved record: settle it
                // instead of leaving a non-trimmable Sending row forever.
                settleReservedText(
                    target,
                    opId,
                    text,
                    SessionTextRoute.COMPANION,
                    SessionTextDeliveryState.Failed(SESSION_CHANGED_BEFORE_SEND_REASON),
                )
                return@action
            }
            val result = activeEngine.invokeDesktopActionCorrelated(
                DesktopCompanionAction("paste_text", text).copy(
                    actionId = opId,
                    expectedTarget = expectedTarget,
                    expectedTargetGeneration = expectedGeneration,
                ),
            )
            if (!isCurrent()) {
                // The result cannot be trusted against a replaced session —
                // and the paste may have applied on the host.
                settleReservedText(
                    target,
                    opId,
                    text,
                    SessionTextRoute.COMPANION,
                    SessionTextDeliveryState.Failed(SESSION_CHANGED_DURING_SEND_REASON),
                )
                return@action
            }
            result
                .onSuccess { correlated ->
                    // Op-id matching: an acknowledgment settles exactly the
                    // record it echoes; a late ack for one submission never
                    // settles another.
                    if (correlated.operationId == null || correlated.operationId == opId) {
                        reduce {
                            state.copy(
                                companionSnapshot = correlated.snapshot.withNotificationContentConsent(state.notificationContentEnabled),
                                companionTextSubmissions = acknowledgeTextSubmission(state.companionTextSubmissions, target, opId),
                            )
                        }
                    } else {
                        quietTextDelivery(target, opId)
                    }
                }.onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    // A stale destination names the current target so the user
                    // can re-target explicitly; a retry stays bound to the
                    // record's captured target and never lands elsewhere silently.
                    failTextDelivery(
                        target,
                        opId,
                        if (error is DesktopCompanionStaleDestinationException) {
                            staleDestinationReason(error.currentTarget)
                        } else {
                            error.message ?: "The text could not be delivered."
                        },
                    )
                }
        }
    }

    /**
     * Deliver one reserved literal submission: the fire-and-forget transport
     * has no application-level ack, so a drained batch settles sent-quiet; a
     * dispatch that found no live route — or stopped mid-batch, leaving an
     * UNCERTAIN outcome — settles FAILED, never a quiet success and never an
     * automatic retry.
     */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.deliverLiteralText(
        target: String,
        text: String,
        opId: String,
    ) {
        val events = streamTextSubmission(text)
        if (events.isEmpty()) {
            // Unreachable through the reject-first gate (the literal limit is
            // checked before anything is reserved); settle honestly regardless.
            failTextDelivery(target, opId, literalTextLimitReason(text) ?: "The text could not be encoded for this transport.")
            return
        }
        when (val dispatch = dispatchLiteralInput(events)) {
            is LiteralInputDispatch.Sent -> settleReservedText(
                target,
                opId,
                text,
                SessionTextRoute.LITERAL,
                SessionTextDeliveryState.SentUnacknowledged,
            )

            is LiteralInputDispatch.PartialSend -> settleReservedText(
                target,
                opId,
                text,
                SessionTextRoute.LITERAL,
                SessionTextDeliveryState.Failed(
                    "The text may have partially applied (${dispatch.delivered} of ${events.size} events: ${dispatch.reason}). " +
                        "Sending again may duplicate it.",
                ),
            )

            is LiteralInputDispatch.Failed -> settleReservedText(
                target,
                opId,
                text,
                SessionTextRoute.LITERAL,
                SessionTextDeliveryState.Failed(dispatch.reason),
            )
        }
    }

    /**
     * Settle one reserved literal record with its honest outcome. If the
     * history was wiped mid-delivery (auto-reconnect resets it while the
     * dispatch was suspended), the cleared draft left this record as the ONLY
     * copy of the text: re-insert it with the outcome instead of losing it.
     */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.settleReservedText(
        target: String,
        opId: String,
        text: String,
        route: SessionTextRoute,
        delivery: SessionTextDeliveryState,
    ) {
        // One pure step against live state: transition the tracked record, or
        // restore it after a history wipe (the cleared draft left this record
        // as the only copy of the text), or respect an explicit user discard.
        reduce {
            state.copy(
                companionTextSubmissions = settleReservedTextSubmission(
                    state.companionTextSubmissions,
                    state.dismissedTextOpIds,
                    target,
                    SessionTextSubmission(opId, text, route, delivery),
                    delivery is SessionTextDeliveryState.SentUnacknowledged,
                ),
            )
        }
    }

    /** Settle one reserved in-flight record as sent-quiet (no application-level ack exists). */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.quietTextDelivery(
        target: String,
        opId: String,
    ) {
        reduce {
            state.copy(
                companionTextSubmissions = markTextSentUnacknowledged(state.companionTextSubmissions, target, opId),
            )
        }
    }

    /** Settle one reserved record as FAILED with [reason] — the text stays user-owned in the record. */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.failTextDelivery(
        target: String,
        opId: String,
        reason: String,
    ) {
        reduce {
            state.copy(
                companionTextSubmissions = failTextSubmission(state.companionTextSubmissions, target, opId, reason),
            )
        }
    }

    private var companionPreviewSequence = 0L

    fun requestCompanionPreview() = intent {
        val activeEngine = engine ?: return@intent
        val snapshot = state.companionSnapshot ?: return@intent
        if (!snapshot.supported || "focused_preview" !in snapshot.capabilities) return@intent
        val address = snapshot.windows.firstOrNull { it.focused }?.address ?: return@intent
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val sequence = ++companionPreviewSequence
        fun isCurrent() =
            engine === activeEngine && sequence == companionPreviewSequence && state.connectionStatus == ConnectionStatus.CONNECTED
        reduce { state.copy(companionPreviewLoading = true, companionPreviewError = null) }
        companionRequests.action {
            if (!isCurrent()) return@action
            try {
                if (state.companionSnapshot?.supported != true || "focused_preview" !in state.companionSnapshot!!.capabilities) {
                    reduce { state.copy(companionPreviewError = "Preview is no longer available on this host.") }
                    return@action
                }
                val currentSnapshot = state.companionSnapshot ?: return@action
                val request = DesktopCompanionAction("focused_preview", address).scopedTo(currentSnapshot)
                val result = activeEngine.invokeDesktopAction(request)
                if (!isCurrent()) return@action
                result.onSuccess { snapshot ->
                    val preview = snapshot.focusedPreview
                    val sameWindow = preview?.status != "ready" ||
                        (
                            preview.windowAddress == address &&
                                snapshot.windows.any { it.address == address && it.focused }
                            )
                    reduce {
                        if (isCurrent()) {
                            state.copy(
                                companionSnapshot = snapshot.withNotificationContentConsent(state.notificationContentEnabled),
                                companionPreview = preview.takeIf { sameWindow },
                                companionPreviewError = if (!sameWindow) "The focused window changed. Try again." else null,
                            )
                        } else {
                            state
                        }
                    }
                }.onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    reduce { if (isCurrent()) state.copy(companionPreviewError = error.message ?: "Preview is unavailable.") else state }
                }
            } finally {
                reduce { if (isCurrent()) state.copy(companionPreviewLoading = false) else state }
            }
        }
    }

    private var nativeMediaSequence = 0L

    fun setDesktopVideoEnabled(enabled: Boolean) = intent {
        if (!state.nativeVideoSession || state.connectionStatus != ConnectionStatus.CONNECTED || state.nativeVideoChanging) return@intent
        val activeEngine = engine ?: return@intent
        val sequence = ++nativeMediaSequence
        fun isCurrent() = engine === activeEngine && sequence == nativeMediaSequence && state.connectionStatus == ConnectionStatus.CONNECTED
        reduce { state.copy(nativeVideoChanging = true, nativeVideoError = null) }
        activeEngine.setDesktopVideoEnabled(enabled)
            .onSuccess {
                if (!isCurrent()) return@onSuccess
                if (enabled) {
                    nativePathStartedAtMs = videoStallNowMs()
                    lastNativeFrameAtMs = 0L
                    lastCaptureIdleHealthyAtMs = 0L
                }
                // The engine verified the media acknowledgment. Preserve the
                // desktop metadata instead of requesting it again on a toggle.
                reduce {
                    state.copy(
                        companionSnapshot = state.companionSnapshot?.copy(videoEnabled = enabled),
                        companionErrorMessage = null,
                        nativeVideoEnabled = enabled,
                        nativeVideoChanging = false,
                        nativeVideoError = null,
                    )
                }
            }
            .onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                if (isCurrent()) {
                    reduce {
                        state.copy(nativeVideoChanging = false, nativeVideoError = error.message ?: "Screen sharing could not be changed.")
                    }
                }
            }
    }

    /** Probe Sunshine before pairing or starting; the preview never implies a live stream. */
    fun probeSunshine() = sunshineOrchestrator.probeSunshine()

    fun beginSunshinePairing() = sunshineOrchestrator.beginSunshinePairing()

    fun cancelSunshinePairing() = sunshineOrchestrator.cancelSunshinePairing()

    fun setSunshineVideoEnabled(enabled: Boolean) = sunshineOrchestrator.setSunshineVideoEnabled(enabled)

    /**
     * Literal keyboard/pointer input from the fine-control remote — the ONE
     * session-owned dispatch entry every literal sender calls (hardware keys,
     * gestures, chords, key accessories). The route is chosen once per batch
     * from live state in [dispatchLiteralInput]: a live Sunshine stream carries
     * the batch on its own connection, otherwise the events travel the
     * session's authenticated connection (MSG_INPUT) with the video fully
     * stopped. The composition-time gate only enables/disables the remote UI;
     * it never decides the route, so a held chord that hands off between
     * transports mid-press still lands whole on each side. Concurrent
     * senders serialize inside the dispatcher's exclusive input transaction,
     * so overlapping intents can never interleave one batch's planning with
     * another's commit. A failed dispatch updates the ONE consolidated
     * interruption line in the session state (never a stack of per-batch
     * toasts): the per-batch reason stays reachable behind Details.
     */
    fun sendLiteralInput(events: List<SunshineInputEvent>) = intent {
        if (events.isEmpty() ||
            state.connectionStatus != ConnectionStatus.CONNECTED ||
            !state.permissions.allowsInput() ||
            (state.sunshineOnly && sunshineStreamController.state.value.phase != SunshineStreamPhase.STREAMING)
        ) {
            return@intent
        }
        deliverLiteralInput(events)
    }

    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.deliverLiteralInput(
        events: List<SunshineInputEvent>,
        referenceSize: LiteralInputReferenceSize? = null,
    ) {
        // A move-only batch is a transient pointer sample (e.g. a hover over
        // the remote picture while the connection is down): its failure loses
        // nothing the user owns — the next move supersedes it — so it never
        // raises the interruption line. Keys, clicks, scroll and text do.
        val transient = events.isTransientPointerSample
        when (val dispatch = dispatchLiteralInput(events, referenceSize)) {
            is LiteralInputDispatch.Failed -> if (!transient) {
                recordLiteralInputInterruption("Input couldn’t reach the computer: ${dispatch.reason}")
            }

            is LiteralInputDispatch.PartialSend -> if (!transient) {
                recordLiteralInputInterruption(
                    "Input outcome is uncertain: ${dispatch.delivered} of ${events.size} events may have applied " +
                        "(${dispatch.reason}). Nothing was re-sent automatically.",
                )
            }

            is LiteralInputDispatch.Sent -> Unit
        }
    }

    /** Append one interrupted batch to the consolidated line — one state, updated, never N toasts. */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.recordLiteralInputInterruption(
        detail: String,
    ) {
        reduce { state.copy(literalInputInterruption = state.literalInputInterruption.recordInterruption(detail)) }
    }

    /** The user acknowledges the interruption line; the diagnostics history goes with it. */
    fun dismissLiteralInputInterruption() = intent {
        if (state.literalInputInterruption != null) {
            reduce { state.copy(literalInputInterruption = null) }
        }
    }

    /**
     * One literal dispatch for every caller, serialized inside the
     * dispatcher's exclusive input transaction. The route is decided once per
     * batch from live state — re-read AFTER the transaction boundary is
     * acquired — and the outcome is explicit: null is never used, so a
     * route-loss race reports failure instead of quiet success.
     */
    private suspend fun dispatchLiteralInput(
        events: List<SunshineInputEvent>,
        referenceSize: LiteralInputReferenceSize? = null,
    ): LiteralInputDispatch {
        val current = container.stateFlow.value
        val reference =
            referenceSize ?: literalInputReferenceSize(current.companionSnapshot, current.displays, current.selectedDisplayIndex)
        return literalInputDispatcher.dispatch(events, reference)
    }

    /**
     * Consent for host-notification banner popups; the quiet indicator and inbox stay either way (RVW-W).
     */
    fun setNotificationBanners(enabled: Boolean) = intent {
        try {
            configRepository.updateConfig { config ->
                config.copy(app = config.app.copy(notificationBanners = enabled))
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t save the notification setting. Try again."))
        }
    }

    /**
     * Per-computer consent for reading host-notification CONTENT (N06): bodies
     * are stripped client-side unless the user opted in for this computer.
     * The count and provider availability stay either way.
     */
    fun setNotificationContent(enabled: Boolean) = intent {
        val hostId = state.hostId
        if (hostId.isBlank()) return@intent
        try {
            configRepository.updateConfig { config ->
                val hosts = config.viewer.notificationContentHosts.toMutableSet()
                if (enabled) hosts += hostId else hosts -= hostId
                config.copy(viewer = config.viewer.copy(notificationContentHosts = hosts))
            }
            // The toggle takes effect at once: bodies already received leave the
            // state here rather than waiting for the config collector's pass,
            // and the HOST stops transmitting them from the next request on.
            engine?.setNotificationContentSubscription(enabled)
            reduce {
                state.copy(
                    notificationContentEnabled = enabled,
                    companionSnapshot = state.companionSnapshot?.withNotificationContentConsent(enabled),
                )
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(SessionSideEffect.ShowToast("Couldn’t save the notification setting. Try again."))
        }
    }

    fun startSunshineStream() = sunshineOrchestrator.startSunshineStream()

    fun stopSunshineStream() = sunshineOrchestrator.stopSunshineStream(resumeOnForeground = false)

    /** Resume once after app foregrounding; a failed stream gets one explicit lifecycle retry. */
    fun resumeSunshineStream() = sunshineOrchestrator.resumeSunshineStream()

    fun onSessionBackground() {
        if (closed || (sessionBackgrounded && !foregroundResuming)) return
        sessionBackgrounded = true
        visibilityGeneration++
        foregroundResuming = false
        val owner = engine
        owner?.setAppForeground(false)
        reconnectGeneration++
        autoReconnectJob?.cancel()
        autoReconnectJob = null
        if (automaticConnectOwner != null) activeConnectJob?.cancel()
        automaticConnectOwner = null
        sunshineOrchestrator.stopSunshineStream(resumeOnForeground = true)
        backgroundCleanupJob = intent {
            // Recovery feedback can retire a retry generation while this cleanup
            // is queued. Held input still belongs to the captured engine.
            if (closed || !sessionBackgrounded || engine !== owner) return@intent
            literalInputDispatcher.releaseHeld()
            sessionInput.flushModifiers(owner)
            if (publishTerminalConnectionOutcome()) return@intent
            if (lastAutoReconnectMessage != null && state.connectionStatus == ConnectionStatus.CONNECTING) {
                reduce { state.copy(connectionStatus = ConnectionStatus.RECONNECTING) }
            }
        }
    }

    fun onSessionForeground() {
        if (closed || !sessionBackgrounded || foregroundResuming) return
        foregroundResuming = true
        val visibilityOwner = ++visibilityGeneration
        val generation = reconnectGeneration
        val hostId = container.stateFlow.value.hostId
        scope.launch {
            // Release the previous foreground's held keys before new input is
            // admitted; repeated foreground notifications share this recovery.
            backgroundCleanupJob?.join()
            if (closed || visibilityGeneration != visibilityOwner) return@launch
            sessionBackgrounded = false
            foregroundResuming = false
            engine?.setAppForeground(true)
            sunshineOrchestrator.resumeSunshineStream()
            intent {
                if (closed || sessionBackgrounded || state.hostId != hostId || lastProfile == null) return@intent
                if (publishTerminalConnectionOutcome()) return@intent
                val deferred = deferredConnectionEvent
                deferredConnectionEvent = null
                if (deferred != null) {
                    onEngineConnectionEvent(deferred.first, deferred.second)
                    return@intent
                }
                if (reconnectGeneration != generation) return@intent
                if (state.connectionStatus == ConnectionStatus.RECONNECTING || state.connectionStatus == ConnectionStatus.ERROR) {
                    lastAutoReconnectMessage?.let { scheduleAutoReconnect(it, resumeImmediately = true) }
                }
            }
        }
    }

    /** Opens the deck on a Sunshine-only computer: its stream, pairing and input, without desktop controls. */
    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.startSunshineOnly(
        address: String,
        knownName: String?,
    ) {
        companionSession = true
        val name = knownName ?: sunshineOrchestrator.probeHost(address).getOrNull()?.name?.takeIf { it.isNotBlank() } ?: address
        val sunshineHostIdValue = sunshineHostId(address)
        val savedSunshineIdentity = credentialVault.sunshineIdentity(sunshineHostIdValue) != null
        val contentConsent = configRepository.getConfig().viewer.notificationContentHosts.contains(sunshineHostIdValue)
        reduce {
            state.copy(
                hostId = sunshineHostIdValue,
                hostDisplayName = name,
                companionMode = true,
                companionDeckVisible = true,
                sunshineOnly = true,
                sunshineIdentityAvailable = savedSunshineIdentity,
                companionLoading = false,
                companionSnapshot = com.lumina.engine.protocol.DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = true),
                resolvedEndpoint = address,
                connectionPath = null,
                notificationContentEnabled = contentConsent,
                connectionStatus = ConnectionStatus.CONNECTED,
            )
        }
        if (state.sunshineVideoEnabled) sunshineOrchestrator.startStream(autoStart = true)
    }

    private suspend fun org.orbitmvi.orbit.syntax.Syntax<SessionUiState, SessionSideEffect>.sendVideoPointerBatch(
        x: Float,
        y: Float,
        edges: List<SunshineInputEvent> = emptyList(),
    ) {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode || !state.permissions.allowsInput()) return
        val frame = frameSink.value ?: return
        if (frame.width <= 0 || frame.height <= 0 || !x.isFinite() || !y.isFinite()) return
        deliverLiteralInput(
            listOf(SunshineInputEvent.MoveAbsolute(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))) + edges,
            LiteralInputReferenceSize(frame.width, frame.height),
        )
    }

    fun sendAbsoluteTap(normalizedX: Float, normalizedY: Float) = intent {
        sendVideoPointerBatch(normalizedX, normalizedY, listOf(SunshineInputEvent.Button(0, true), SunshineInputEvent.Button(0, false)))
    }

    fun sendTrackpadTap() = intent {
        sendVideoPointerBatch(
            state.trackpadCursorX,
            state.trackpadCursorY,
            listOf(SunshineInputEvent.Button(0, true), SunshineInputEvent.Button(0, false)),
        )
    }

    fun sendTrackpadDrag(deltaX: Float, deltaY: Float, canvasWidth: Float, canvasHeight: Float) = intent {
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = frameSink.value ?: return@intent
        val drag =
            sessionInput.trackpadDragResult(
                cursorX = state.trackpadCursorX,
                cursorY = state.trackpadCursorY,
                deltaX = deltaX,
                deltaY = deltaY,
                canvasWidth = canvasWidth,
                canvasHeight = canvasHeight,
                frame = frame,
            ) ?: return@intent
        val (point, norm) = drag
        lastTrackpadMoveMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
        reduce {
            state.copy(
                trackpadCursorX = norm.first,
                trackpadCursorY = norm.second,
            )
        }
        sessionInput.sendEvent(engine, InputEvent.MouseMove(point.x, point.y, frame.width, frame.height), state.permissions)
    }

    fun togglePointerMode() = viewportController.togglePointerMode()

    private var lastTrackpadMoveMs = 0L

    /**
     * One pointer, whoever moves it (as in Chrome Remote Desktop): when the computer's own
     * mouse moves and the phone's trackpad is idle, the phone's pointer jumps there, and the
     * next trackpad drag carries on from that spot.
     */
    private fun followRealPointer(cursor: com.lumina.engine.protocol.RemoteCursor) = intent {
        if (!cursor.visible || cursor.x !in 0f..1f || cursor.y !in 0f..1f) return@intent
        // The docked trackpad sends through the literal route; it starts from the real pointer too.
        literalInputDispatcher.followRealPointer(cursor.x, cursor.y)
        if (kotlin.time.Clock.System.now().toEpochMilliseconds() - lastTrackpadMoveMs < 400) return@intent
        if (kotlin.math.abs(cursor.x - state.trackpadCursorX) < 0.002f && kotlin.math.abs(cursor.y - state.trackpadCursorY) < 0.002f) {
            return@intent
        }
        reduce { state.copy(trackpadCursorX = cursor.x, trackpadCursorY = cursor.y) }
    }

    fun toggleKeyboardSheet() = intent {
        if (state.browserScreenViewOnly) return@intent
        val visible = !state.keyboardSheetVisible
        interactionLogger.action("screen.session", if (visible) "keyboard.open" else "keyboard.close")
        reduce {
            state.copy(
                keyboardSheetVisible = visible,
                touchBarSheetVisible = if (visible) false else state.touchBarSheetVisible,
            )
        }
    }

    fun closeKeyboardSheet() = intent {
        reduce { state.copy(keyboardSheetVisible = false) }
    }

    fun toggleTouchBarSheet() = intent {
        if (!state.macVncTarget) return@intent
        val visible = !state.touchBarSheetVisible
        interactionLogger.action("screen.session", if (visible) "touch_bar.open" else "touch_bar.close")
        reduce {
            state.copy(
                touchBarSheetVisible = visible,
                keyboardSheetVisible = if (visible) false else state.keyboardSheetVisible,
            )
        }
    }

    fun closeTouchBarSheet() = intent {
        reduce { state.copy(touchBarSheetVisible = false) }
    }

    fun sendRemoteText(text: String, mode: RemoteTextDeliveryMode = RemoteTextDeliveryMode.TYPE) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED ||
            state.watchOnlyMode ||
            text.isEmpty()
        ) {
            return@intent
        }
        sessionInput
            .sendText(engine, text, mode, state.permissions)
            ?.onSuccess {
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        when (mode) {
                            RemoteTextDeliveryMode.PASTE -> "Pasted to remote"
                            RemoteTextDeliveryMode.TYPE -> "Sent to remote"
                        },
                    ),
                )
            }?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t send text"))
            }
    }

    fun sendAbsoluteMove(normalizedX: Float, normalizedY: Float) = intent {
        sendVideoPointerBatch(normalizedX, normalizedY)
    }

    fun sendAbsoluteButtonDown(normalizedX: Float, normalizedY: Float, button: Int) = intent {
        if (button !in 0..2) return@intent
        sendVideoPointerBatch(normalizedX, normalizedY, listOf(SunshineInputEvent.Button(button, true)))
    }

    fun sendAbsoluteButtonUp(button: Int) = intent {
        if (button !in 0..2) return@intent
        if (sessionBackgrounded || state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val reference = frameSink.value?.let { LiteralInputReferenceSize(it.width, it.height) }
        deliverLiteralInput(listOf(SunshineInputEvent.Button(button, false)), reference)
    }

    fun sendRightClick(normalizedX: Float, normalizedY: Float) = intent {
        sendVideoPointerBatch(normalizedX, normalizedY, listOf(SunshineInputEvent.Button(1, true), SunshineInputEvent.Button(1, false)))
    }

    fun sendMouseScroll(deltaX: Int, deltaY: Int) = sendMouseScroll(deltaX.toFloat(), deltaY.toFloat())

    fun sendMouseScroll(deltaX: Float, deltaY: Float) = intent {
        if (!deltaX.isFinite() ||
            !deltaY.isFinite() ||
            state.connectionStatus != ConnectionStatus.CONNECTED ||
            state.watchOnlyMode ||
            deltaX == 0f &&
            deltaY == 0f
        ) {
            return@intent
        }
        deliverLiteralInput(listOf(SunshineInputEvent.Scroll(deltaX, deltaY)))
    }

    fun updateViewportTransform(zoom: Float, panX: Float, panY: Float) = viewportController.updateViewportTransform(zoom, panX, panY)

    fun resetViewportTransform() = viewportController.resetViewportTransform()

    fun showDisplayPicker() = displayController.showDisplayPicker()

    fun dismissDisplayPicker() = displayController.dismissDisplayPicker()

    fun selectDisplay(index: Int) = displayController.selectDisplay(index)

    fun cycleDisplay() = displayController.cycleDisplay()

    fun syncClipboardToHost(text: String) = intent {
        if (state.browserScreenViewOnly) return@intent
        engine
            ?.sendClipboard(ClipboardPayload(text = text))
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Pasted to remote clipboard"))
            }?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t read the clipboard. Copy it again and retry."))
            }
    }

    fun sendFromClipboard() = intent {
        when (val outcome = sessionRemoteIo.sendClipboardToHost(engine, state.permissions)) {
            SessionRemoteIo.ClipboardSendOutcome.Empty -> notifyClipboardEmpty()
            is SessionRemoteIo.ClipboardSendOutcome.TextPaste -> {
                outcome.result
                    ?.onSuccess { postSideEffect(SessionSideEffect.ShowToast("Pasted to remote")) }
                    ?.onFailure { error ->
                        postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t paste on the other computer. Try again."))
                    }
            }
            is SessionRemoteIo.ClipboardSendOutcome.ImageTransfer -> {
                outcome.result
                    ?.onSuccess {
                        postSideEffect(SessionSideEffect.ShowToast("Sending ${outcome.fileName}…"))
                    }?.onFailure { error ->
                        postSideEffect(
                            SessionSideEffect.ShowToast(error.message ?: "Couldn’t send photo"),
                        )
                    }
            }
            SessionRemoteIo.ClipboardSendOutcome.ImageStageFailed -> {
                postSideEffect(
                    SessionSideEffect.ShowToast("Couldn’t prepare that photo for sending"),
                )
            }
        }
    }

    fun notifyClipboardEmpty() = intent {
        postSideEffect(
            SessionSideEffect.ShowToast(
                "Nothing to send — copy text or a photo on this device first",
            ),
        )
    }

    fun notifyFilePickerUnavailable() = intent {
        postSideEffect(SessionSideEffect.ShowToast("File transfer isn’t available on this device yet"))
    }

    fun notifyFileStagingFailed() = intent {
        postSideEffect(SessionSideEffect.ShowToast("Couldn’t prepare that file for sending"))
    }

    fun openRemoteFinder() = finderController.openRemoteFinder()

    fun closeRemoteFinder() = finderController.closeRemoteFinder()

    fun refreshRemoteFinder() = finderController.refreshRemoteFinder()

    fun openRemoteFinderPath(path: String) = finderController.openRemoteFinderPath(path)

    fun remoteFinderNavigateUp() = finderController.remoteFinderNavigateUp()

    fun downloadRemoteFinderFile(entry: RemoteFileEntry) = finderController.downloadRemoteFinderFile(entry)

    fun downloadRemoteFinderFolder(entry: RemoteFileEntry) = finderController.downloadRemoteFinderFolder(entry)

    fun beginFolderUploadSelection(): com.lumina.ui.viewmodel.session.SessionFinderController.FolderUploadSelection? =
        if (closed) null else finderController.beginFolderUploadSelection()

    fun uploadSelectedFolder(selection: com.lumina.ui.viewmodel.session.SessionFinderController.FolderUploadSelection, path: String): Job =
        if (closed) {
            teardownScope.launch { /* A selected user folder is never app-owned staging. */ }
        } else {
            finderController.uploadSelectedFolder(selection, path)
        }

    fun uploadToRemoteFinderDirectory(localPath: String): Job = if (closed) {
        teardownScope.launch { sessionRemoteIo.discardStagedUpload(localPath) }
    } else {
        finderController.uploadToRemoteFinderDirectory(localPath)
    }

    fun uploadFile(path: String): Job = if (closed) {
        teardownScope.launch { sessionRemoteIo.discardStagedUpload(path) }
    } else {
        intent {
            if (path.isBlank()) {
                postSideEffect(SessionSideEffect.ShowToast("No file selected"))
                return@intent
            }
            val fileName = sessionRemoteIo.fileNameOf(path)
            sessionRemoteIo
                .uploadFile(engine, path, state.permissions)
                .onSuccess {
                    postSideEffect(SessionSideEffect.ShowToast("Sending $fileName…"))
                }.onFailure { error ->
                    postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t send file"))
                }
        }
    }

    fun cancelFileTransfer(id: String) = intent {
        val owner = engine ?: return@intent
        val transfer = state.fileTransfers.firstOrNull { it.transferId == id } ?: return@intent
        if (!transfer.canCancel || transfer.state.isTerminal || transfer.state == FileTransferState.Cancelling) return@intent
        reduce {
            state.copy(
                fileTransfers = state.fileTransfers.map {
                    if (it.transferId ==
                        id
                    ) {
                        it.copy(state = FileTransferState.Cancelling)
                    } else {
                        it
                    }
                },
            )
        }
        // Native delivery is bounded but must not hold the serialized input intent queue.
        scope.launch {
            val result = try {
                owner.cancelFileTransfer(id)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            intent {
                if (closed || engine !== owner) return@intent
                result.onFailure {
                    reduce {
                        state.copy(
                            fileTransfers = state.fileTransfers.map { current ->
                                if (current.transferId == id && current.state == FileTransferState.Cancelling) transfer else current
                            },
                        )
                    }
                    postSideEffect(SessionSideEffect.ShowToast("Couldn’t stop this transfer. Try again."))
                }
            }
        }
    }

    private suspend fun disposeProtocolEngine(owner: ProtocolEngine?) {
        if (owner == null) return
        try {
            sessionRemoteIo.retireEngine(owner)
        } finally {
            try {
                owner.disconnect()
            } finally {
                // A staged source can stay open until native transfer teardown completes.
                sessionRemoteIo.retireEngine(owner, retryPendingDeletes = true)
            }
        }
    }

    fun exportReceivedFile(completionToken: String) = intent {
        if (closed) return@intent
        val available = state.fileTransfers.any {
            (it.receivedFileToken ?: it.receivedFolderToken) == completionToken &&
                it.state == FileTransferState.Completed &&
                it.direction == com.lumina.engine.protocol.TransferDirection.DOWNLOAD
        }
        if (available) receivedFilesHistory.save(completionToken)
    }

    fun showReceivedFiles() {
        if (closed) return
        scope.launch {
            com.lumina.ui.platform.showReceivedFiles().onFailure { error ->
                intent {
                    if (closed) return@intent
                    postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t open received files. Try again."))
                }
            }
        }
    }

    fun dismissFileTransfer(id: String) = intent {
        val transfer = state.fileTransfers.firstOrNull { it.transferId == id } ?: return@intent
        if (!transfer.state.isTerminal) return@intent
        dismissedFileTransfers.add(id)
        if (dismissedFileTransfers.size > 64) dismissedFileTransfers.remove(dismissedFileTransfers.first())
        reduce { state.copy(fileTransfers = state.fileTransfers.filterNot { it.transferId == id }) }
        (transfer.receivedFileToken ?: transfer.receivedFolderToken)?.let { token ->
            receivedFilesHistory.dismiss(token)
        }
    }
}

/**
 * User-friendly connection-failure copy. Classification itself lives in the engine's
 * single sniffer ([RustBridgeErrorMapping.classify]); this only maps the resulting
 * [ConnectionFailureKind] to the actionable messages surfaced via
 * [SessionUiState.errorMessage].
 */
internal fun classifyConnectionError(error: Throwable): String {
    if (error is com.lumina.engine.runtime.RuntimeIdentityGateException) return ConnectionErrorMessages.APP_UPDATE_REQUIRED
    (error as? RouteResolutionException)?.detail?.let { return it }
    return when (RustBridgeErrorMapping.classify(error)) {
        ConnectionFailureKind.Auth -> ConnectionErrorMessages.AUTH_FAILED
        ConnectionFailureKind.Relay -> ConnectionErrorMessages.RELAY_ERROR
        ConnectionFailureKind.Timeout -> ConnectionErrorMessages.NETWORK_TIMEOUT
        ConnectionFailureKind.Refused -> ConnectionErrorMessages.CONNECTION_REFUSED
        ConnectionFailureKind.HostNotFound -> ConnectionErrorMessages.HOST_NOT_FOUND
        is ConnectionFailureKind.Negotiation -> (error as? com.lumina.engine.rust.FfiException)?.message
            ?.takeIf(String::isNotBlank) ?: "Video settings are incompatible. Update the host and try again."
        // Unsupported certificates, unreachable routes and generic transport blips
        // have no dedicated copy — they read as a plain "couldn't connect".
        ConnectionFailureKind.Unsupported,
        ConnectionFailureKind.Unreachable,
        ConnectionFailureKind.Transient,
        is ConnectionFailureKind.Unknown,
        -> ConnectionErrorMessages.GENERIC
    }
}

internal fun sunshinePreferredCodec(serverFlags: UInt, decoderCodecs: Set<String>): String? {
    val advertised = buildSet {
        if ((serverFlags and 0x0001_0000u) != 0u) add("av1")
        if ((serverFlags and 0x0000_0100u) != 0u) add("hevc")
        if ((serverFlags and 0x0000_0001u) != 0u) add("h264")
    }
    return listOf("av1", "hevc", "h264").firstOrNull { it in advertised && it in decoderCodecs }
}

internal object ConnectionErrorMessages {
    const val APP_UPDATE_REQUIRED = "Update or reinstall Lumina, then try again."
    const val HOST_NOT_FOUND = "Host not found — check the address and try again"
    const val CONNECTION_REFUSED = "Connection refused — is Lumina running on the remote computer?"
    const val AUTH_FAILED = "Authentication failed — check your password"
    const val NETWORK_TIMEOUT = "Network timeout — check your internet connection"
    const val RELAY_ERROR = "Couldn’t reach the connection server. It may be down; try again in a moment."
    const val GENERIC = "Couldn’t connect. Check that the other device is online."
}

/**
 * A typed address worth asking Sunshine about: a bare host name or IP, or one on Sunshine's
 * own port. Paired computers, VNC/RDP endpoints and other ports are left alone.
 */
internal fun plainSunshineCandidate(hostId: String): String? {
    val value = hostId.trim()
    if (value.isEmpty() || "://" in value || value.startsWith("cert_") || value.any { it.isWhitespace() || it == '/' }) return null
    if (value.startsWith('[')) return value.takeIf { it.endsWith(']') }
    return when (value.count { it == ':' }) {
        0 -> value
        // Sunshine's ports, including its web page (47990) that people often copy.
        1 -> value.substringBefore(':').takeIf { value.substringAfter(':') in setOf("47984", "47989", "47990", "48010") }
        else -> null
    }
}

/**
 * The N06 consent gate, applied where companion snapshots cross into UI state:
 * without per-computer consent, every notification's summary and body are
 * replaced with empty strings BEFORE any reducer-surfaced UI can see them.
 * Ids and app names stay (so the indicator's count and the inbox's app rows
 * keep working), and a snapshot with nothing to strip is returned as-is.
 */
internal fun DesktopCompanionSnapshot.withoutNotificationContent(): DesktopCompanionSnapshot =
    if (notifications.none { it.summary.isNotBlank() || it.body.isNotBlank() }) {
        this
    } else {
        copy(notifications = notifications.map { it.copy(summary = "", body = "") })
    }

/** [withoutNotificationContent] unless consent was given; the snapshot boundary every reduce applies. */
internal fun DesktopCompanionSnapshot.withNotificationContentConsent(contentEnabled: Boolean): DesktopCompanionSnapshot =
    if (contentEnabled) this else withoutNotificationContent()

/**
 * Video starts ON only for a genuinely new session — a different host, or the
 * session kind flipping between companion and full (RVW-D). Reconnect attempts
 * and retries of the same session keep the person's explicit choice, so video
 * turned off stays off across a reconnect until they turn it back on (the
 * stream start path no-ops while sunshineVideoEnabled is false).
 */
internal fun nextSunshineVideoEnabled(
    previousValue: Boolean,
    previousHostId: String,
    nextHostId: String,
    previousCompanionMode: Boolean,
    nextCompanionMode: Boolean,
    reconnecting: Boolean,
): Boolean = if (reconnecting || (previousHostId == nextHostId && previousCompanionMode == nextCompanionMode)) {
    previousValue
} else {
    true
}

/** A Lumina host that hasn't paired with this device; the connect dialog explains how. */
internal const val NOT_PAIRED_MESSAGE =
    "This computer hasn’t paired with this device yet. On it, click Lumina in the bar, turn sharing on, " +
        "and scan the code with your phone’s camera. You only do this once."
