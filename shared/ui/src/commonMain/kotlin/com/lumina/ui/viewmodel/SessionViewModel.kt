package com.lumina.ui.viewmodel

import com.lumina.connectivity.ConnectivityManager
import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsClipboard
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionAsset
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.quality.AdaptiveQualityLevel
import com.lumina.engine.quality.QualityPreset
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.eventlog.InteractionLogger
import com.lumina.plugins.SessionPluginCoordinator
import com.lumina.ui.components.RemoteSpecialKey
import com.lumina.ui.components.RemoteTextDeliveryMode
import com.lumina.ui.platform.ReceivedFilesHistory
import com.lumina.ui.preview.HostPreviewStore
import com.lumina.ui.text.UiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.session.NativeStreamPerformanceBackend
import com.lumina.ui.viewmodel.session.SessionAccessAsk
import com.lumina.ui.viewmodel.session.SessionAdaptiveQuality
import com.lumina.ui.viewmodel.session.SessionChatController
import com.lumina.ui.viewmodel.session.SessionCompanionController
import com.lumina.ui.viewmodel.session.SessionConnectCoordinator
import com.lumina.ui.viewmodel.session.SessionConnectFlow
import com.lumina.ui.viewmodel.session.SessionConnectionAttempts
import com.lumina.ui.viewmodel.session.SessionConnectionLifecycle
import com.lumina.ui.viewmodel.session.SessionDeckPreferences
import com.lumina.ui.viewmodel.session.SessionDisplayController
import com.lumina.ui.viewmodel.session.SessionFeatureController
import com.lumina.ui.viewmodel.session.SessionFinderController
import com.lumina.ui.viewmodel.session.SessionInputActions
import com.lumina.ui.viewmodel.session.SessionInputController
import com.lumina.ui.viewmodel.session.SessionLaunchCredential
import com.lumina.ui.viewmodel.session.SessionMediaServices
import com.lumina.ui.viewmodel.session.SessionProtocolOpener
import com.lumina.ui.viewmodel.session.SessionRemoteIo
import com.lumina.ui.viewmodel.session.SessionRuntime
import com.lumina.ui.viewmodel.session.SessionStreamChannels
import com.lumina.ui.viewmodel.session.SessionTextController
import com.lumina.ui.viewmodel.session.SessionTransferController
import com.lumina.ui.viewmodel.session.SessionTunnelController
import com.lumina.ui.viewmodel.session.SessionVideoHealthWatch
import com.lumina.ui.viewmodel.session.SessionViewportController
import com.lumina.ui.viewmodel.session.SessionViewportTransform
import com.lumina.ui.viewmodel.session.StreamPerformanceComparison
import com.lumina.ui.viewmodel.session.SunshineSessionOrchestrator
import com.lumina.ui.viewmodel.session.VideoHealth
import com.lumina.ui.viewmodel.session.slice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.koin.core.annotation.Factory
import org.koin.core.annotation.Named
import org.orbitmvi.orbit.OrbitContainer
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer

/**
 * The session screen's model: a thin facade over cohesive collaborators that
 * each own one slice of [SessionUiState] — connection lifecycle
 * ([SessionConnectFlow], [SessionConnectionLifecycle]), input
 * ([SessionInputController]), clipboard and files ([SessionTransferController],
 * [SessionFinderController]), the companion deck ([SessionCompanionController]),
 * media features ([SessionFeatureController]), performance
 * ([SessionAdaptiveQuality], [SessionVideoHealthWatch]) and Sunshine video
 * ([SunshineSessionOrchestrator]).
 *
 * All of them reduce ONE Orbit container, so every intent still sees a
 * consistent snapshot; screens collect the per-slice flows below
 * ([connectionState], [inputState], …) so a change in one slice doesn't
 * recompose UI that renders another.
 */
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
    private val receivedFilesHistory: ReceivedFilesHistory,
) : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
    private val runtime = SessionRuntime(parentScope, sessionRemoteIo)
    private val scope = runtime.scope

    override val container: OrbitContainer<SessionUiState, SessionUiState, SessionSideEffect> =
        scope.orbitContainer(SessionUiState())

    // ── Per-slice state ─────────────────────────────────────────────────────────
    val connectionState: StateFlow<SessionConnectionState> = container.stateFlow.slice { it.connection }
    val inputState: StateFlow<SessionInputState> = container.stateFlow.slice { it.input }
    val displayState: StateFlow<SessionDisplayState> = container.stateFlow.slice { it.display }
    val transferState: StateFlow<SessionTransferState> = container.stateFlow.slice { it.transfers }
    val companionState: StateFlow<SessionCompanionState> = container.stateFlow.slice { it.companion }
    val mediaState: StateFlow<SessionMediaState> = container.stateFlow.slice { it.media }
    val toolsState: StateFlow<SessionToolsState> = container.stateFlow.slice { it.tools }
    val performanceState: StateFlow<SessionPerformanceState> = container.stateFlow.slice { it.performance }
    val videoState: StateFlow<SessionVideoState> = container.stateFlow.slice { it.video }

    // ── High-frequency side-channels (never routed through Orbit) ──────────────
    private val channels = SessionStreamChannels()
    val frameFlow: StateFlow<VideoFrame?> = channels.frames
    val remoteCursorFlow: StateFlow<RemoteCursor?> = channels.remoteCursor
    val collaboratorCursorFlow: StateFlow<List<CollaboratorCursor>> = channels.collaboratorCursors
    val metricsFlow: StateFlow<StreamMetrics> = channels.metrics

    /** Independent Sunshine surface; semantic companion controls remain usable without it. */
    val sunshineStreamController = SunshineStreamController()

    internal val performanceComparison = StreamPerformanceComparison(
        scope,
        NativeStreamPerformanceBackend(
            engine = { runtime.engine.takeIf { container.stateFlow.value.connection.connectionStatus == ConnectionStatus.CONNECTED } },
            inputAllowed = {
                val state = container.stateFlow.value
                !state.input.watchOnlyMode && SessionPermissionPolicy.checkInput(state.input.permissions) == PermissionDecision.Allow
            },
        ),
    )

    private val videoHealthWatch = SessionVideoHealthWatch(runtime, sunshineStreamController) { container.stateFlow.value }
    val videoHealth: StateFlow<VideoHealth> = videoHealthWatch.health

    /** Monotonic clock for the health watcher; tests drive it. */
    internal var videoStallNowMs: () -> Long
        get() = videoHealthWatch.nowMs
        set(value) {
            videoHealthWatch.nowMs = value
        }

    private val adaptiveQuality = SessionAdaptiveQuality(this, runtime) { performanceComparison.state.value.busy }

    /** Monotonic clock for congestion evidence; tests advance it with metrics. */
    internal var adaptiveQualityNowMs: () -> Long
        get() = adaptiveQuality.nowMillis
        set(value) {
            adaptiveQuality.nowMillis = value
        }

    /** Current adaptive quality rung (EXCELLENT→CRITICAL). */
    val adaptiveQualityLevel: StateFlow<AdaptiveQualityLevel> = adaptiveQuality.level

    /** User-selected preset. AUTO adapts to the network; the others freeze the level. */
    val qualityPreset: StateFlow<QualityPreset> = adaptiveQuality.preset

    // ── Collaborators ───────────────────────────────────────────────────────────
    private val attempts = SessionConnectionAttempts(runtime)
    private val input =
        SessionInputController(this, runtime, sessionInput, sessionMedia, interactionLogger, sunshineStreamController, channels)
    val trackpadCursorFlow = input.pointerController.position
    private val transfers = SessionTransferController(this, runtime, sessionRemoteIo, receivedFilesHistory)
    private val companion =
        SessionCompanionController(this, runtime, attempts, configRepository, sessionConnect, videoHealthWatch) {
            lifecycle.scheduleAutoReconnect(it)
        }
    private val accessAsk = SessionAccessAsk(this) { connect(it) }
    private val viewportController =
        SessionViewportController(
            host = this,
            configRepository = configRepository,
            interactionLogger = interactionLogger,
            frameProvider = { channels.currentFrame },
            resetPointer = input.pointerController::reset,
        )
    private val featureController =
        SessionFeatureController(
            host = this,
            sessionMedia = sessionMedia,
            pointerPosition = { trackpadCursorFlow.value },
            interactionLogger = interactionLogger,
            engineProvider = { runtime.engine },
        )
    private val tunnelController = SessionTunnelController(host = this, engineProvider = { runtime.engine })
    private val chatController = SessionChatController(host = this, engineProvider = { runtime.engine })
    private val displayController = SessionDisplayController(host = this, engineProvider = { runtime.engine })
    private val finderController =
        SessionFinderController(
            host = this,
            sessionRemoteIo = sessionRemoteIo,
            interactionLogger = interactionLogger,
            engineProvider = { runtime.engine },
        )
    private val sunshineOrchestrator =
        SunshineSessionOrchestrator(
            host = this,
            scope = scope,
            credentialVault = credentialVault,
            streamController = sunshineStreamController,
            companionSessionProvider = { runtime.companionSession },
            streamQualityProvider = { StreamQualityProfiles.resolve(configRepository.getConfig().streaming) },
            onStreamAuthenticated = sessionConnect::recordSuccessfulConnection,
        )
    private val deckPreferences = SessionDeckPreferences(this, configRepository)
    private val textController = SessionTextController(this, { runtime.engine }, companion.requests) { events ->
        input.dispatchLiteralInput(events)
    }
    private val engineObserver = sessionEngineObserver()
    private val protocolOpener =
        SessionProtocolOpener(
            host = this,
            runtime = runtime,
            attempts = attempts,
            connectivity = connectivity,
            engineFactory = engineFactory,
            pluginCoordinator = pluginCoordinator,
            configRepository = configRepository,
            sessionConnect = sessionConnect,
            interactionLogger = interactionLogger,
            credentialVault = credentialVault,
            engineObserver = { engineObserver },
            adaptiveQuality = adaptiveQuality,
            videoHealth = videoHealthWatch,
            sunshine = { sunshineOrchestrator },
            companion = { companion },
            features = { featureController },
            finder = { finderController },
            scheduleAutoReconnect = { lifecycle.scheduleAutoReconnect(it) },
        )
    private val connectFlow =
        SessionConnectFlow(
            host = this,
            runtime = runtime,
            attempts = attempts,
            sessionConnect = sessionConnect,
            pluginCoordinator = pluginCoordinator,
            configRepository = configRepository,
            interactionLogger = interactionLogger,
            rustBridge = rustBridge,
            credentialVault = credentialVault,
            sunshine = { sunshineOrchestrator },
            companion = { companion },
            accessAsk = accessAsk,
            resetPointer = input.pointerController::reset,
            scheduleAutoReconnect = { lifecycle.scheduleAutoReconnect(it) },
            opener = protocolOpener,
        )
    private val lifecycle: SessionConnectionLifecycle =
        SessionConnectionLifecycle(
            host = this,
            runtime = runtime,
            attempts = attempts,
            connectFlow = { connectFlow },
            configRepository = configRepository,
            interactionLogger = interactionLogger,
            hostPreviewStore = hostPreviewStore,
            sessionMedia = sessionMedia,
            sessionInput = sessionInput,
            channels = channels,
            videoHealth = videoHealthWatch,
            adaptiveQuality = adaptiveQuality,
            performanceComparison = performanceComparison,
            sunshine = { sunshineOrchestrator },
            engineObserver = { engineObserver },
            releaseHeldInput = { input.releaseHeld() },
        )

    init {
        companion.start()
        input.start()
        scope.launch {
            // SessionFeatureController clears cursors in Orbit state when Together
            // mode is turned off; the canvas reads the side-channel now, so mirror
            // that clear here. Setting an unchanged value is a no-op for collectors.
            container.stateFlow.collect { state ->
                if (!state.media.collaborationEnabled) channels.clearCollaboratorCursors()
            }
        }
        videoHealthWatch.start(scope)
        transfers.start()
    }

    private fun sessionEngineObserver() = SessionEngineObserver(
        scope = scope,
        framePublication = channels.framePublication,
        onRemoteCursor = {
            channels.publishRemoteCursor(it)
            it?.let(input::followRealPointer)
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
                if (!performanceComparison.state.value.busy) adaptiveQuality.updateMetrics(metrics)
                // The performance slice still feeds session diagnostics and
                // the developer metrics panel; mirror it through Orbit only
                // when a value those consumers render changes, so an
                // unchanged tick skips the reduce pipeline entirely.
                if (channels.publishMetrics(metrics)) {
                    intent {
                        reduce {
                            state.copy(
                                performance = state.performance.copy(
                                    metrics = metrics,
                                ),
                            )
                        }
                    }
                }
            }
        },
        onHostIdle = videoHealthWatch::noteHostIdle,
        onFrame = frameHandler@{ frame, presets, resolved, lease ->
            // Recording may block and must never hold the publication boundary.
            if (frame.isDecodedPicture) {
                sessionMedia.maybeRecordVideoFrame(frame, isCurrent = {
                    lease.isCurrent
                })?.let(featureController::finishInterruptedRecording)
            }
            var presetsChanged = false
            val published = lease.publish {
                val current = channels.currentFrame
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
                if (frame.isDecodedPicture) videoHealthWatch.noteNativeFrame()
                // Frames bypass Orbit so they do not contend with input intents.
                presetsChanged = channels.publishFrame(frame, presets, resolved)
            }
            if (!published) return@frameHandler
            // Viewport/display presets change rarely (only on a resolution change), so only
            // enqueue a reduce when they actually differ — keeps frames off the intent queue.
            if (presetsChanged) {
                intent {
                    if (!lease.isCurrent) return@intent
                    reduce {
                        state.copy(
                            display = state.display.copy(
                                availableViewportPresets = presets,
                                viewportPreset = resolved,
                            ),
                        )
                    }
                }
            }
        },
        onDisplays = { owner, displays, isCurrent ->
            displayController.onDisplays(displays) { isCurrent() && runtime.engine === owner }
        },
        onClipboardPreview = { preview, showToast -> transfers.onClipboardPreview(preview, showToast) },
        onFileTransfer = transfers::onFileTransfers,
        onCollabCursor = channels::publishCollaboratorCursor,
        onClipboardSyncActive = { active -> transfers.onClipboardSyncActive(active) },
        onRemoteAudio = audioHandler@{ frame, lease ->
            if (!lease.isCurrent) return@audioHandler
            sessionMedia.maybeRecordAudioFrame(frame) { lease.isCurrent }?.let(featureController::finishInterruptedRecording)
            if (!lease.isCurrent) return@audioHandler
            sessionMedia.playRemoteAudio(frame) { lease.isCurrent }?.let { error ->
                intent {
                    if (!lease.isCurrent) return@intent
                    reduce {
                        state.copy(
                            media = state.media.copy(
                                audioEnabled = false,
                            ),
                        )
                    }
                    runtime.engine?.stopAudio()
                    postSideEffect(SessionSideEffect.ShowToast(verbatim(error)))
                }
            }
        },
        onChat = chatController::onChatMessage,
        onConnectionEvent = { owner, event -> lifecycle.onEngineConnectionEvent(owner, event) },
        clipboardPermitted = {
            val current = container.stateFlow.value
            !runtime.closed &&
                !runtime.sessionBackgrounded &&
                !current.connection.browserScreenViewOnly &&
                current.input.permissions.allowsClipboard()
        },
    )

    // ── Connection lifecycle ────────────────────────────────────────────────────
    fun connect(
        hostId: String,
        profile: ConnectionProfile? = null,
        companionMode: Boolean = false,
        launchCredential: SessionLaunchCredential? = null,
    ): Job {
        accessAsk.retire()
        return connectFlow.connect(hostId, profile, companionMode, launchCredential)
    }

    fun submitVncPassword(password: String, username: String? = null) = connectFlow.submitVncPassword(password, username)

    fun dismissVncAuth() = connectFlow.dismissVncAuth()

    fun submitRdpPassword(password: String, username: String, domain: String?) = connectFlow.submitRdpPassword(password, username, domain)

    fun dismissRdpAuth() = connectFlow.dismissRdpAuth()

    fun confirmCertTrust() = connectFlow.confirmCertTrust()

    fun rejectCertTrust() = connectFlow.rejectCertTrust()

    /** True when the unpaired computer can be asked from here. */
    val canAskToConnect: Boolean get() = accessAsk.canAsk

    fun askToConnect() = accessAsk.ask()

    fun cancelAskToConnect() = accessAsk.cancel()

    fun retryConnect(): Job {
        accessAsk.retire()
        return lifecycle.retryConnect()
    }

    fun disconnect(): Job {
        accessAsk.retire()
        return lifecycle.disconnect()
    }

    fun close() {
        accessAsk.retire()
        lifecycle.close()
    }

    fun onSessionBackground() = lifecycle.onSessionBackground()

    fun onSessionForeground() = lifecycle.onSessionForeground()

    /** Reflect the viewer's position in the relay connection queue (null once promoted). */
    fun setQueuePosition(position: Int?) = intent {
        reduce {
            state.copy(
                connection = state.connection.copy(
                    queuePosition = position,
                ),
            )
        }
    }

    // ── Permissions ─────────────────────────────────────────────────────────────
    fun respondToPermissionRequest(granted: Boolean, always: Boolean) = input.respondToPermissionRequest(granted, always)

    fun showPermissionRequest(action: String, reason: String, requestId: String = "") =
        input.showPermissionRequest(action, reason, requestId)

    fun requestPermission(action: String, reason: String) = input.requestPermission(action, reason)

    fun updatePermission(transform: (SessionPermissions) -> SessionPermissions) = input.updatePermission(transform)

    // ── Quality ─────────────────────────────────────────────────────────────────
    fun setQualityPreset(preset: QualityPreset) = adaptiveQuality.setPreset(preset)

    // ── Viewport and displays ───────────────────────────────────────────────────
    fun toggleViewportPresetBar() = viewportController.toggleViewportPresetBar()

    fun selectViewportPreset(presetId: String) = viewportController.selectViewportPreset(presetId)

    fun cycleViewportPreset() = viewportController.cycleViewportPreset()

    fun togglePointerMode() = viewportController.togglePointerMode()

    /**
     * Pinch-zoom camera side-channel, mirroring [frameFlow]: it changes on every
     * pointer event of a pinch, so only the video canvas (and overlays aligned to
     * it) observe it, never the whole session screen through [SessionUiState].
     */
    val viewportTransformFlow: StateFlow<SessionViewportTransform>
        get() = viewportController.transform

    fun updateViewportTransform(zoom: Float, panX: Float, panY: Float) = viewportController.updateViewportTransform(zoom, panX, panY)

    fun resetViewportTransform() = viewportController.resetViewportTransform()

    fun toggleToolbar() = intent {
        reduce {
            state.copy(
                display = state.display.copy(
                    toolbarVisible = !state.display.toolbarVisible,
                ),
            )
        }
    }

    fun showDisplayPicker() = displayController.showDisplayPicker()

    fun dismissDisplayPicker() = displayController.dismissDisplayPicker()

    fun selectDisplay(index: Int) = displayController.selectDisplay(index)

    fun cycleDisplay() = displayController.cycleDisplay()

    // ── Media features ──────────────────────────────────────────────────────────
    fun performPowerAction(action: PowerAction) = featureController.performPowerAction(action)

    fun toggleCollaboration() = featureController.toggleCollaboration()

    fun toggleAudio() = featureController.toggleAudio()

    fun toggleRecording() = featureController.toggleRecording()

    fun toggleWatchOnlyMode() = featureController.toggleWatchOnlyMode()

    /** Send whiteboard/annotation strokes to the host (see [SessionFeatureController]). */
    fun sendWhiteboard(pathsJson: String) = featureController.sendWhiteboard(pathsJson)

    /** Toggle the transparent annotation overlay over the stream. */
    fun toggleAnnotationMode() = featureController.toggleAnnotationMode()

    fun takeScreenshot(copyToClipboard: Boolean = false) = featureController.takeScreenshot(copyToClipboard)

    /** Saves the current decoded Sunshine surface without capturing app chrome. */
    fun takeSunshineScreenshot(copyToClipboard: Boolean = false) = sunshineOrchestrator.takeSunshineScreenshot(copyToClipboard)

    fun switchSides() = featureController.switchSides()

    fun transferSession(targetDeviceId: String, message: String?) = featureController.transferSession(targetDeviceId, message)

    fun toggleVpn() = featureController.toggleVpn()

    fun toggleReverseScroll() = featureController.toggleReverseScroll()

    // ── Chat and tunnels ────────────────────────────────────────────────────────
    fun toggleChat() = chatController.toggleChat()

    suspend fun sendChatMessage(text: String): Boolean = chatController.sendChatMessage(text)

    fun toggleTunnelSheet() = tunnelController.toggleTunnelSheet()

    fun refreshTunnels() = tunnelController.refreshTunnels()

    fun openTunnel(localPort: Int) = tunnelController.openTunnel(localPort)

    fun closeTunnel(tunnelId: String) = tunnelController.closeTunnel(tunnelId)

    // ── Input ───────────────────────────────────────────────────────────────────
    fun sendRemoteSpecialKey(key: RemoteSpecialKey) = input.sendRemoteSpecialKey(key)

    fun sendRemoteKey(keyCode: Int) = input.sendRemoteKey(keyCode)

    fun sendRemoteKeyDown(keyCode: Int, nowMs: Long = sessionInput.nowMs()) = input.sendRemoteKeyDown(keyCode, nowMs)

    fun sendRemoteKeyUp(keyCode: Int) = input.sendRemoteKeyUp(keyCode)

    fun pollRemoteKeyRepeat(nowMs: Long = sessionInput.nowMs()) = input.pollRemoteKeyRepeat(nowMs)

    fun flushRemoteModifiers() = input.flushRemoteModifiers()

    fun sendImeCommit(text: String) = input.sendImeCommit(text)

    fun reportCursor(x: Float, y: Float, active: Boolean) = input.reportCursor(x, y, active)

    internal fun noteFramePresented(timestampUs: Long?) { runtime.engine?.noteFramePresented(timestampUs) }

    fun sendRemoteInput(event: InputEvent) = input.sendRemoteInput(event)

    fun sendLiteralInput(events: List<SunshineInputEvent>) = input.sendLiteralInput(events)

    fun dismissLiteralInputInterruption() = input.dismissLiteralInputInterruption()

    fun sendAbsoluteTap(normalizedX: Float, normalizedY: Float) = input.sendAbsoluteTap(normalizedX, normalizedY)

    fun sendTrackpadTap() = input.sendTrackpadTap()

    fun sendTrackpadDrag(deltaX: Float, deltaY: Float, canvasWidth: Float, canvasHeight: Float) =
        input.sendTrackpadDrag(deltaX, deltaY, canvasWidth, canvasHeight)

    fun sendAbsoluteMove(normalizedX: Float, normalizedY: Float) = input.sendAbsoluteMove(normalizedX, normalizedY)

    fun sendAbsoluteButtonDown(normalizedX: Float, normalizedY: Float, button: Int) =
        input.sendAbsoluteButtonDown(normalizedX, normalizedY, button)

    fun sendAbsoluteButtonUp(button: Int) = input.sendAbsoluteButtonUp(button)

    fun sendRightClick(normalizedX: Float, normalizedY: Float) = input.sendRightClick(normalizedX, normalizedY)

    fun sendMouseScroll(deltaX: Int, deltaY: Int) = sendMouseScroll(deltaX.toFloat(), deltaY.toFloat())

    fun sendMouseScroll(deltaX: Float, deltaY: Float) = input.sendMouseScroll(deltaX, deltaY)

    fun sendRemoteText(text: String, mode: RemoteTextDeliveryMode = RemoteTextDeliveryMode.TYPE) = input.sendRemoteText(text, mode)

    fun toggleKeyboardSheet() = input.toggleKeyboardSheet()

    fun closeKeyboardSheet() = input.closeKeyboardSheet()

    fun toggleTouchBarSheet() = input.toggleTouchBarSheet()

    fun closeTouchBarSheet() = input.closeTouchBarSheet()

    // ── Companion deck ──────────────────────────────────────────────────────────
    fun toggleCompanionDeck() = companion.toggleDeck()

    fun openCompanionDeck() = companion.openDeck()

    fun closeCompanionDeck() = companion.closeDeck()

    fun toggleCompanionFavorite(favorite: CompanionFavorite) = deckPreferences.toggleFavorite(favorite)

    fun moveCompanionFavorite(favoriteKey: String, delta: Int) = deckPreferences.moveFavorite(favoriteKey, delta)

    fun setCompanionDeckLayout(layout: CompanionDeckLayout) = deckPreferences.setLayout(layout)

    fun undoDesktopMove() = companion.undoDesktopMove()
    fun dismissDesktopActionFeedback() {
        companion.dismissActionFeedback()
    }

    fun refreshDesktopCompanion() = companion.refreshDesktopCompanion()

    /** Decorative reads stay outside Orbit's action feedback and control queue. */
    fun companionIconLoader(): (suspend (List<String>) -> Result<List<DesktopCompanionAsset>>)? = companion.iconLoader()

    fun invokeDesktopAction(action: DesktopCompanionAction) = companion.invokeDesktopAction(action)

    fun requestCompanionPreview() = companion.requestPreview()

    fun setDesktopVideoEnabled(enabled: Boolean) = companion.setDesktopVideoEnabled(enabled)

    fun setNotificationBanners(enabled: Boolean) = companion.setNotificationBanners(enabled)

    fun setNotificationContent(enabled: Boolean) = companion.setNotificationContent(enabled)

    fun submitSessionText(target: String, text: String, onDecided: (UiText?) -> Unit) =
        textController.submitSessionText(target, text, onDecided)

    fun retrySessionText(target: String, opId: String, onDecided: (UiText?) -> Unit) =
        textController.retrySessionText(target, opId, onDecided)

    fun sendSessionTextToCurrentFocus(target: String, opId: String, onDecided: (UiText?) -> Unit) =
        textController.sendSessionTextToCurrentFocus(target, opId, onDecided)

    fun dismissSessionText(target: String, opId: String) = textController.dismissSessionText(target, opId)

    // ── Sunshine video ──────────────────────────────────────────────────────────
    /** Probe Sunshine before pairing or starting; the preview never implies a live stream. */
    fun probeSunshine() = sunshineOrchestrator.probeSunshine()

    fun beginSunshinePairing() = sunshineOrchestrator.beginSunshinePairing()

    fun cancelSunshinePairing() = sunshineOrchestrator.cancelSunshinePairing()

    fun setSunshineVideoEnabled(enabled: Boolean) = sunshineOrchestrator.setSunshineVideoEnabled(enabled)

    fun startSunshineStream() = sunshineOrchestrator.startSunshineStream()

    fun stopSunshineStream() = sunshineOrchestrator.stopSunshineStream(resumeOnForeground = false)

    /** Resume once after app foregrounding; a failed stream gets one explicit lifecycle retry. */
    fun resumeSunshineStream() = sunshineOrchestrator.resumeSunshineStream()

    // ── Clipboard and files ─────────────────────────────────────────────────────
    fun syncClipboardToHost(text: String) = transfers.syncClipboardToHost(text)

    fun sendFromClipboard() = transfers.sendFromClipboard()

    fun notifyClipboardEmpty() = transfers.notifyClipboardEmpty()

    fun notifyFilePickerUnavailable() = transfers.notifyFilePickerUnavailable()

    fun notifyFileStagingFailed() = transfers.notifyFileStagingFailed()

    fun openRemoteFinder() = finderController.openRemoteFinder()

    fun closeRemoteFinder() = finderController.closeRemoteFinder()

    fun refreshRemoteFinder() = finderController.refreshRemoteFinder()

    fun openRemoteFinderPath(path: String) = finderController.openRemoteFinderPath(path)

    fun remoteFinderNavigateUp() = finderController.remoteFinderNavigateUp()

    fun downloadRemoteFinderFile(entry: RemoteFileEntry) = finderController.downloadRemoteFinderFile(entry)

    fun downloadRemoteFinderFolder(entry: RemoteFileEntry) = finderController.downloadRemoteFinderFolder(entry)

    fun beginFolderUploadSelection(): SessionFinderController.FolderUploadSelection? =
        if (runtime.closed) null else finderController.beginFolderUploadSelection()

    fun uploadSelectedFolder(selection: SessionFinderController.FolderUploadSelection, path: String): Job = if (runtime.closed) {
        runtime.teardownScope.launch { /* A selected user folder is never app-owned staging. */ }
    } else {
        finderController.uploadSelectedFolder(selection, path)
    }

    fun beginFileUploadSelection(): SessionFinderController.FileUploadSelection? =
        if (runtime.closed) null else finderController.beginFileUploadSelection()

    fun uploadSelectedFile(selection: SessionFinderController.FileUploadSelection?, path: String): Job = if (runtime.closed) {
        runtime.teardownScope.launch { sessionRemoteIo.discardStagedUpload(path) }
    } else {
        finderController.uploadSelectedFile(selection, path)
    }

    fun uploadFile(path: String): Job = transfers.uploadFile(path)

    internal fun beginToolbarUpload() = transfers.currentUploadOwner()

    internal fun uploadToolbarFile(owner: com.lumina.ui.viewmodel.session.SessionTransferController.UploadOwner, path: String): Job =
        transfers.uploadFile(path, owner)

    fun cancelFileTransfer(id: String) = transfers.cancelFileTransfer(id)

    fun exportReceivedFile(completionToken: String) = transfers.exportReceivedFile(completionToken)

    /** Accepted downloads are local work; recovery must not require a live remote session. */
    fun retrySavingDownloads() = transfers.retrySavingDownloads()

    fun showReceivedFiles() = transfers.showReceivedFiles()

    fun dismissFileTransfer(id: String) = transfers.dismissFileTransfer(id)
}
