package com.luminaflex.ui.viewmodel

import com.luminaflex.connectivity.ConnectivityManager
import com.luminaflex.domain.model.AdaptiveStreamTuner
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.RemotePointerMode
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.ui.components.RemoteTextDeliveryMode
import com.luminaflex.ui.platform.ClipboardContent
import com.luminaflex.ui.platform.observeLocalClipboardChanges
import com.luminaflex.ui.platform.readClipboardContent
import com.luminaflex.ui.platform.stageClipboardImageForTransfer
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.preview.HostPreviewStore
import com.luminaflex.connectivity.usecase.ConnectToHostUseCase
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.CollaboratorCursor
import com.luminaflex.engine.protocol.FileTransferProgress
import com.luminaflex.engine.protocol.FileTransferRequest
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.protocol.RemoteFileEntry
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.ProtocolEngineFactory
import com.luminaflex.engine.protocol.TransferDirection
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamQualityProfile
import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.domain.security.CertTrustPolicy
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.platform.stageRelayHostCert
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.plugins.SessionPluginCoordinator
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.koin.core.annotation.Factory
import org.koin.core.annotation.Named
import org.orbitmvi.orbit.container

data class SessionUiState(
    val hostId: String = "",
    val hostDisplayName: String = "",
    val connectionPath: com.luminaflex.domain.model.ConnectivityPath? = null,
    val resolvedEndpoint: String? = null,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val errorMessage: String? = null,
    val metrics: StreamMetrics = StreamMetrics(),
    val latestFrame: VideoFrame? = null,
    val displays: List<RemoteDisplay> = emptyList(),
    val selectedDisplayIndex: Int = 0,
    val displayPickerVisible: Boolean = false,
    val toolbarVisible: Boolean = true,
    val curtainMode: Boolean = false,
    val collaborationEnabled: Boolean = false,
    val collaboratorCursors: Map<String, CollaboratorCursor> = emptyMap(),
    val audioEnabled: Boolean = false,
    val clipboardPreview: String? = null,
    val clipboardSyncActive: Boolean = false,
    val fileTransferStatus: String? = null,
    val fileTransferProgress: FileTransferProgress? = null,
    val viewportPreset: ViewportPreset = ViewportPreset.Full,
    val viewportPresetBarVisible: Boolean = false,
    val availableViewportPresets: List<ViewportPreset> = ViewportPreset.defaults,
    val streamQualityLabel: String = "Smart · 1080p",
    val keyboardSheetVisible: Boolean = false,
    val finderVisible: Boolean = false,
    val finderLoading: Boolean = false,
    val finderListing: RemoteDirectoryListing? = null,
    val pointerMode: RemotePointerMode = RemotePointerMode.TRACKPAD,
    val trackpadCursorX: Float = 0.5f,
    val trackpadCursorY: Float = 0.5f,
    /** When true, the stream is view-only — no mouse, tap, or keyboard input is sent to the host. */
    val watchOnlyMode: Boolean = false,
    /** Bilinear filtering when scaling the stream to the viewer window. */
    val smoothScaling: Boolean = true,
    /** Pinch-zoom scale for tablet viewport (1 = fit). */
    val viewportZoom: Float = 1f,
    val viewportPanX: Float = 0f,
    val viewportPanY: Float = 0f,
    val pendingCertTrust: PendingCertTrust? = null,
)

data class PendingCertTrust(
    val hostId: String,
    val displayName: String,
    val fingerprint: String,
)

sealed interface SessionSideEffect {
    data object Disconnected : SessionSideEffect
    data class ShowToast(val message: String) : SessionSideEffect
}

@Factory
class SessionViewModel(
    private val connectToHost: ConnectToHostUseCase,
    private val connectivity: ConnectivityManager,
    private val engineFactory: ProtocolEngineFactory,
    private val pluginCoordinator: SessionPluginCoordinator,
    private val configRepository: ConfigRepository,
    private val hostPreviewStore: HostPreviewStore,
    private val interactionLogger: InteractionLogger,
    private val rustBridge: RustEngineBridge,
    @Named("main") private val scope: CoroutineScope,
) : ContainerHost<SessionUiState, SessionSideEffect> {

    override val container: Container<SessionUiState, SessionSideEffect> =
        scope.container(SessionUiState())

    init {
        scope.launch {
            configRepository.observeConfig().collectLatest { config ->
                intent {
                    reduce { state.copy(smoothScaling = config.viewer.smoothScaling) }
                }
            }
        }
    }

    private var engine: ProtocolEngine? = null
    private var lastProfile: ConnectionProfile? = null
    private var adaptiveTuner: AdaptiveStreamTuner? = null
    private var adaptiveQualityEnabled: Boolean = false
    private var lastAdaptiveTuneMs: Long = 0L
    private var clipboardSyncJob: Job? = null
    private var lastLocalClipboardSent: String? = null
    private var lastRemoteClipboardReceived: String? = null
    private var suppressLocalClipboardSyncUntil = kotlin.time.Instant.DISTANT_PAST
    private var pendingNegotiated: NegotiatedSession? = null

    fun connect(hostId: String, profile: ConnectionProfile) = intent {
        if (state.connectionStatus == ConnectionStatus.CONNECTING ||
            state.connectionStatus == ConnectionStatus.NEGOTIATING ||
            state.connectionStatus == ConnectionStatus.CONNECTED
        ) {
            return@intent
        }

        lastProfile = profile
        interactionLogger.setSessionContext(hostId = hostId)
        interactionLogger.action("screen.session", "session.connect_start", mapOf("host_id" to hostId))
        val config = configRepository.getConfig()
        val viewerConfig = config.viewer
        val savedPresetId = viewerConfig.lastViewportPresetId
        val pointerMode = RemotePointerMode.fromId(viewerConfig.lastPointerMode)
        val displayName = when {
            viewerConfig.lastConnectedHostId == hostId &&
                !viewerConfig.lastConnectedHostName.isNullOrBlank() ->
                viewerConfig.lastConnectedHostName!!
            profile.name.isNotBlank() && profile.name != "Default" -> profile.name
            else -> hostId
        }
        reduce {
            state.copy(
                hostId = hostId,
                hostDisplayName = displayName,
                connectionStatus = ConnectionStatus.CONNECTING,
                errorMessage = null,
                viewportPreset = ViewportPreset.byId(savedPresetId),
                pointerMode = pointerMode,
                trackpadCursorX = 0.5f,
                trackpadCursorY = 0.5f,
                smoothScaling = viewerConfig.smoothScaling,
            )
        }
        pluginCoordinator.ensureBuiltins()

        val streaming = config.streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        val negotiated = try {
            connectToHost(
                profile = profile,
                hostCaps = StreamQualityProfiles.hostCapability(),
                clientCaps = StreamQualityProfiles.clientCapability(streaming),
            )
        } catch (error: Exception) {
            val message = error.message ?: "Couldn't connect. Check that the other device is online."
            interactionLogger.state(
                "screen.session",
                "connection_status",
                mapOf("status" to ConnectionStatus.ERROR.name, "error" to message),
            )
            reduce {
                state.copy(
                    connectionStatus = ConnectionStatus.ERROR,
                    errorMessage = message,
                )
            }
            postSideEffect(SessionSideEffect.ShowToast(message))
            return@intent
        }

        reduce {
            state.copy(
                connectionPath = negotiated.connectionPath,
                resolvedEndpoint = negotiated.hostAddress ?: negotiated.relayEndpoint,
                streamQualityLabel = "${qualityProfile.label} · ${negotiated.agreed.maxResolution.width}×${negotiated.agreed.maxResolution.height}",
            )
        }

        if (negotiated.agreed.e2ee) {
            val certPath = negotiated.hostCertB64?.let(::stageRelayHostCert)?.let(::resolveHostCertPath)
                ?: negotiated.certPath?.let(::resolveHostCertPath)
                ?: resolveHostCertPath(config.viewer.hostCertPath)
            val fingerprint = runCatching { rustBridge.certFingerprint(certPath) }.getOrElse {
                val message = "Couldn't verify host certificate."
                reduce {
                    state.copy(connectionStatus = ConnectionStatus.ERROR, errorMessage = message)
                }
                postSideEffect(SessionSideEffect.ShowToast(message))
                return@intent
            }
            try {
                CertTrustPolicy.verifyOrThrow(
                    hostId = hostId,
                    observedFingerprint = fingerprint,
                    trustedFingerprints = config.security.trustedCertFingerprints,
                )
            } catch (error: SecurityException) {
                val message = error.message ?: "Host certificate fingerprint mismatch."
                reduce {
                    state.copy(connectionStatus = ConnectionStatus.ERROR, errorMessage = message)
                }
                postSideEffect(SessionSideEffect.ShowToast(message))
                return@intent
            }
            if (CertTrustPolicy.needsTrustPrompt(hostId, config.security.trustedCertFingerprints)) {
                pendingNegotiated = negotiated
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.NEGOTIATING,
                        pendingCertTrust = PendingCertTrust(
                            hostId = hostId,
                            displayName = state.hostDisplayName,
                            fingerprint = fingerprint,
                        ),
                    )
                }
                return@intent
            }
        }

        openProtocolConnection(
            hostId = hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
        )
    }

    fun confirmCertTrust() = intent {
        val pending = state.pendingCertTrust ?: return@intent
        val negotiated = pendingNegotiated ?: return@intent
        val profile = lastProfile ?: return@intent
        configRepository.updateConfig { current ->
            current.copy(
                security = current.security.copy(
                    trustedCertFingerprints = current.security.trustedCertFingerprints +
                        (pending.hostId to pending.fingerprint),
                ),
            )
        }
        reduce { state.copy(pendingCertTrust = null) }
        val streaming = configRepository.getConfig().streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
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
        postSideEffect(SessionSideEffect.ShowToast("Connection cancelled."))
    }

    private fun openProtocolConnection(
        hostId: String,
        profile: ConnectionProfile,
        negotiated: NegotiatedSession,
        streaming: StreamingSettings,
        qualityProfile: StreamQualityProfile,
    ) = intent {
        val relayEndpoint = negotiated.relayEndpoint
        if (relayEndpoint != null) {
            connectivity.connectViaRelay(profile.hostId, relayEndpoint)
        } else {
            connectivity.connectP2P(profile.hostId)
        }

        val protocolEngine = engineFactory.create(
            transport = negotiated.agreed.transport,
            capabilities = negotiated.agreed,
        )
        engine = protocolEngine

        adaptiveQualityEnabled = streaming.adaptiveQuality
        adaptiveTuner = if (streaming.adaptiveQuality) {
            AdaptiveStreamTuner(
                ceiling = qualityProfile,
                lockFrameRate = streaming.frameRateLock,
            )
        } else {
            null
        }
        lastAdaptiveTuneMs = 0L

        protocolEngine.connect(negotiated).onSuccess {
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
                    viewer = config.viewer.copy(
                        lastConnectedHostId = hostId,
                        lastConnectedHostName = config.viewer.lastConnectedHostName ?: hostId,
                    ),
                )
            }
            reduce {
                state.copy(
                    connectionStatus = ConnectionStatus.CONNECTED,
                    collaborationEnabled = negotiated.agreed.collaboration,
                    audioEnabled = negotiated.agreed.bidirectionalAudio,
                )
            }
            pluginCoordinator.onSessionConnected(negotiated.sessionId)
            observeEngine(protocolEngine)
        }.onFailure { error ->
            val message = error.message ?: "Couldn't connect. Check that the other device is online."
            interactionLogger.state(
                "screen.session",
                "connection_status",
                mapOf("status" to ConnectionStatus.ERROR.name, "error" to message),
            )
            reduce {
                state.copy(
                    connectionStatus = ConnectionStatus.ERROR,
                    errorMessage = message,
                )
            }
            postSideEffect(SessionSideEffect.ShowToast(message))
        }
        pendingNegotiated = null
    }

    fun retryConnect() = intent {
        val hostId = state.hostId
        val profile = lastProfile ?: return@intent
        engine?.disconnect()
        engine = null
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                errorMessage = null,
                latestFrame = null,
            )
        }
        connect(hostId, profile)
    }

    private fun observeEngine(protocolEngine: ProtocolEngine) {
        scope.launch {
            protocolEngine.observeMetrics().collectLatest { metrics ->
                intent { reduce { state.copy(metrics = metrics) } }
                if (adaptiveQualityEnabled) {
                    maybeTuneStreamQuality(protocolEngine, metrics)
                }
            }
        }
        scope.launch {
            protocolEngine.observeVideoFrames().collectLatest { frame ->
                intent {
                    val streamPreset = if (frame.height > frame.width) {
                        ViewportPreset.matchStream(frame.width, frame.height)
                    } else {
                        null
                    }
                    val presets = buildAvailablePresets(streamPreset)
                    reduce {
                        state.copy(
                            latestFrame = frame,
                            availableViewportPresets = presets,
                            viewportPreset = resolveActivePreset(state.viewportPreset, streamPreset),
                        )
                    }
                }
                pluginCoordinator.onFrameCaptured(frame.width, frame.height)
            }
        }
        scope.launch {
            protocolEngine.observeDisplays().collectLatest { displays ->
                intent {
                    reduce {
                        state.copy(
                            displays = displays,
                            selectedDisplayIndex = displays.firstOrNull()?.index ?: 0,
                        )
                    }
                }
            }
        }
        scope.launch {
            protocolEngine.observeClipboard().collectLatest { text ->
                applyRemoteClipboard(text, showToast = true)
            }
        }
        startLocalClipboardSync(protocolEngine)
        scope.launch {
            protocolEngine.observeFileTransferProgress().collectLatest { progress ->
                intent {
                    reduce {
                        state.copy(
                            fileTransferStatus = formatFileTransferProgress(progress),
                            fileTransferProgress = progress,
                        )
                    }
                }
            }
        }
        scope.launch {
            protocolEngine.observeCollaboratorCursors().collectLatest { cursor ->
                intent {
                    reduce {
                        state.copy(
                            collaboratorCursors = state.collaboratorCursors + (cursor.participantId to cursor),
                        )
                    }
                }
            }
        }
    }

    private fun startLocalClipboardSync(protocolEngine: ProtocolEngine) {
        clipboardSyncJob?.cancel()
        clipboardSyncJob = scope.launch {
            observeLocalClipboardChanges().collectLatest { text ->
                if (Clock.System.now() < suppressLocalClipboardSyncUntil) return@collectLatest
                if (text == lastRemoteClipboardReceived || text == lastLocalClipboardSent) return@collectLatest
                lastLocalClipboardSent = text
                protocolEngine.sendClipboard(ClipboardPayload(text = text))
            }
        }
        intent { reduce { state.copy(clipboardSyncActive = true) } }
    }

    private fun stopClipboardSync() {
        clipboardSyncJob?.cancel()
        clipboardSyncJob = null
        lastLocalClipboardSent = null
        lastRemoteClipboardReceived = null
        suppressLocalClipboardSyncUntil = kotlin.time.Instant.DISTANT_PAST
    }

    private suspend fun applyRemoteClipboard(text: String, showToast: Boolean) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        lastRemoteClipboardReceived = trimmed
        lastLocalClipboardSent = trimmed
        suppressLocalClipboardSyncUntil = Clock.System.now() + 2.seconds
        writeClipboardText(trimmed)
        intent {
            reduce { state.copy(clipboardPreview = trimmed.take(80)) }
            if (showToast) {
                postSideEffect(SessionSideEffect.ShowToast("Clipboard synced from remote"))
            }
        }
    }

    private suspend fun maybeTuneStreamQuality(
        protocolEngine: ProtocolEngine,
        metrics: StreamMetrics,
    ) {
        val tuner = adaptiveTuner ?: return
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastAdaptiveTuneMs < 3_000) return
        lastAdaptiveTuneMs = now

        val tuned = tuner.tune(metrics) ?: return
        protocolEngine.sendStreamConfig(
            maxWidth = tuned.resolution.width,
            maxHeight = tuned.resolution.height,
            bitrateKbps = tuned.targetBitrateKbps,
            maxFps = tuned.targetFps,
            colorSpace = tuned.colorSpace.name,
        )
        intent {
            reduce {
                state.copy(
                    streamQualityLabel = "${tuned.label} · ${tuned.resolution.width}×${tuned.resolution.height}",
                )
            }
        }
    }

    fun disconnect() = intent {
        val hostId = state.hostId
        val frame = state.latestFrame
        interactionLogger.action("screen.session", "session.disconnect", mapOf("host_id" to hostId))
        stopClipboardSync()
        adaptiveTuner = null
        adaptiveQualityEnabled = false
        lastAdaptiveTuneMs = 0L
        engine?.disconnect()
        engine = null
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                viewportPresetBarVisible = false,
                curtainMode = false,
                clipboardSyncActive = false,
                clipboardPreview = null,
            )
        }
        if (hostId.isNotBlank() && frame != null) {
            scope.launch {
                hostPreviewStore.saveFromFrame(hostId, frame)
            }
        }
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

    fun toggleViewportPresetBar() = intent {
        reduce { state.copy(viewportPresetBarVisible = !state.viewportPresetBarVisible) }
    }

    fun selectViewportPreset(presetId: String) = intent {
        val preset = state.availableViewportPresets.find { it.id == presetId }
            ?: ViewportPreset.byId(presetId)
        reduce { state.copy(viewportPreset = preset) }
        persistViewportPreset(preset.id)
        postSideEffect(SessionSideEffect.ShowToast("${preset.label} viewport"))
    }

    fun cycleViewportPreset() = intent {
        val streamFrame = state.latestFrame?.let { it.width to it.height }
        val next = ViewportPreset.cycle(state.viewportPreset, streamFrame)
        val resolved = state.availableViewportPresets.find { it.id == next.id } ?: next
        reduce { state.copy(viewportPreset = resolved, viewportPresetBarVisible = true) }
        persistViewportPreset(resolved.id)
        postSideEffect(SessionSideEffect.ShowToast("${resolved.label} viewport"))
    }

    private suspend fun persistViewportPreset(presetId: String) {
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(lastViewportPresetId = presetId),
            )
        }
    }

    private suspend fun persistPointerMode(mode: RemotePointerMode) {
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(lastPointerMode = mode.id),
            )
        }
    }

    private fun buildAvailablePresets(streamPreset: ViewportPreset?): List<ViewportPreset> =
        buildList {
            addAll(ViewportPreset.defaults)
            streamPreset?.let { add(it) }
        }.distinctBy { it.id }

    private fun resolveActivePreset(
        current: ViewportPreset,
        streamPreset: ViewportPreset?,
    ): ViewportPreset = when {
        current.id == ViewportPreset.Full.id -> current
        current.id == "match_stream" && streamPreset != null -> streamPreset
        else -> current
    }

    fun toggleToolbar() = intent {
        reduce { state.copy(toolbarVisible = !state.toolbarVisible) }
    }

    fun toggleCurtainMode() = intent {
        val enabled = !state.curtainMode
        interactionLogger.action("screen.session", "curtain.toggle", mapOf("enabled" to enabled.toString()))
        engine?.sendCurtain(enabled)
            ?.onSuccess {
                reduce { state.copy(curtainMode = enabled) }
                val message = if (enabled) {
                    "Privacy screen on — locals can't see your desktop"
                } else {
                    "Privacy screen off"
                }
                postSideEffect(SessionSideEffect.ShowToast(message))
            }
            ?.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(error.message ?: "Couldn't toggle privacy screen"),
                )
            }
            ?: run {
                reduce { state.copy(curtainMode = enabled) }
            }
    }

    fun toggleCollaboration() = intent {
        val enabled = !state.collaborationEnabled
        interactionLogger.action("screen.session", "collaboration.toggle", mapOf("enabled" to enabled.toString()))
        if (enabled) {
            engine?.sendCollaboratorCursor(
                participantId = "local",
                name = "You",
                x = state.trackpadCursorX,
                y = state.trackpadCursorY,
                active = true,
            )
        } else {
            engine?.sendCollaboratorCursor(
                participantId = "local",
                name = "You",
                x = 0f,
                y = 0f,
                active = false,
            )
            reduce { state.copy(collaboratorCursors = emptyMap()) }
        }
        reduce { state.copy(collaborationEnabled = enabled) }
        val message = if (enabled) "Together mode on" else "Together mode off"
        postSideEffect(SessionSideEffect.ShowToast(message))
    }

    fun toggleAudio() = intent {
        val enabled = !state.audioEnabled
        interactionLogger.action("screen.session", "audio.toggle", mapOf("enabled" to enabled.toString()))
        if (enabled) {
            engine?.startAudio()
        } else {
            engine?.stopAudio()
        }
        reduce { state.copy(audioEnabled = enabled) }
    }

    fun reportCursor(x: Float, y: Float, active: Boolean) = intent {
        if (!state.collaborationEnabled) return@intent
        engine?.sendCollaboratorCursor(
            participantId = "local",
            name = "You",
            x = x,
            y = y,
            active = active,
        )
    }

    fun toggleWatchOnlyMode() = intent {
        val watchOnly = !state.watchOnlyMode
        interactionLogger.action("screen.session", "watch_only.toggle", mapOf("enabled" to watchOnly.toString()))
        reduce {
            state.copy(
                watchOnlyMode = watchOnly,
                keyboardSheetVisible = if (watchOnly) false else state.keyboardSheetVisible,
            )
        }
        if (watchOnly) {
            postSideEffect(SessionSideEffect.ShowToast("Watch only — your touches won't move the remote mouse"))
        }
    }

    fun sendRemoteInput(event: InputEvent) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        engine?.sendInputEvent(event)
    }

    fun sendAbsoluteTap(normalizedX: Float, normalizedY: Float) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = state.latestFrame ?: return@intent
        val x = (normalizedX * frame.width).toInt().coerceIn(0, frame.width - 1)
        val y = (normalizedY * frame.height).toInt().coerceIn(0, frame.height - 1)
        engine?.sendInputEvent(InputEvent.MouseMove(x, y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    fun sendTrackpadTap() = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = state.latestFrame ?: return@intent
        val x = (state.trackpadCursorX * frame.width).toInt().coerceIn(0, frame.width - 1)
        val y = (state.trackpadCursorY * frame.height).toInt().coerceIn(0, frame.height - 1)
        engine?.sendInputEvent(InputEvent.MouseMove(x, y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    fun sendTrackpadDrag(
        deltaX: Float,
        deltaY: Float,
        canvasWidth: Float,
        canvasHeight: Float,
    ) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = state.latestFrame ?: return@intent
        if (canvasWidth <= 0f || canvasHeight <= 0f) return@intent

        val scale = minOf(canvasWidth / frame.width, canvasHeight / frame.height).coerceAtLeast(0.001f)
        val deltaFrameX = (deltaX / scale).toInt()
        val deltaFrameY = (deltaY / scale).toInt()
        if (deltaFrameX == 0 && deltaFrameY == 0) return@intent

        val currentX = (state.trackpadCursorX * frame.width).toInt()
        val currentY = (state.trackpadCursorY * frame.height).toInt()
        val newX = (currentX + deltaFrameX).coerceIn(0, frame.width - 1)
        val newY = (currentY + deltaFrameY).coerceIn(0, frame.height - 1)

        reduce {
            state.copy(
                trackpadCursorX = newX.toFloat() / frame.width,
                trackpadCursorY = newY.toFloat() / frame.height,
            )
        }
        engine?.sendInputEvent(InputEvent.MouseMove(newX, newY))
    }

    fun togglePointerMode() = intent {
        val next = when (state.pointerMode) {
            RemotePointerMode.TRACKPAD -> RemotePointerMode.ABSOLUTE
            RemotePointerMode.ABSOLUTE -> RemotePointerMode.TRACKPAD
        }
        reduce {
            state.copy(
                pointerMode = next,
                trackpadCursorX = 0.5f,
                trackpadCursorY = 0.5f,
            )
        }
        persistPointerMode(next)
        interactionLogger.action("screen.session", "pointer_mode.change", mapOf("mode" to next.id))
        postSideEffect(SessionSideEffect.ShowToast("${next.label} mode"))
    }

    fun toggleKeyboardSheet() = intent {
        val visible = !state.keyboardSheetVisible
        interactionLogger.action("screen.session", if (visible) "keyboard.open" else "keyboard.close")
        reduce { state.copy(keyboardSheetVisible = visible) }
    }

    fun closeKeyboardSheet() = intent {
        reduce { state.copy(keyboardSheetVisible = false) }
    }

    fun sendRemoteText(
        text: String,
        mode: RemoteTextDeliveryMode = RemoteTextDeliveryMode.PASTE,
    ) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED ||
            state.watchOnlyMode ||
            text.isEmpty()
        ) {
            return@intent
        }
        val result = when (mode) {
            RemoteTextDeliveryMode.PASTE -> engine?.sendPasteText(text)
            RemoteTextDeliveryMode.TYPE -> engine?.sendTextInput(text)
        }
        result?.onSuccess {
            postSideEffect(
                SessionSideEffect.ShowToast(
                    when (mode) {
                        RemoteTextDeliveryMode.PASTE -> "Pasted to remote"
                        RemoteTextDeliveryMode.TYPE -> "Sent to remote"
                    },
                ),
            )
        }?.onFailure { error ->
            postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn't send text"))
        }
    }

    fun sendAbsoluteMove(normalizedX: Float, normalizedY: Float) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = state.latestFrame ?: return@intent
        val x = (normalizedX * frame.width).toInt().coerceIn(0, frame.width - 1)
        val y = (normalizedY * frame.height).toInt().coerceIn(0, frame.height - 1)
        engine?.sendInputEvent(InputEvent.MouseMove(x, y))
    }

    fun sendAbsoluteDragStart(normalizedX: Float, normalizedY: Float) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = state.latestFrame ?: return@intent
        val x = (normalizedX * frame.width).toInt().coerceIn(0, frame.width - 1)
        val y = (normalizedY * frame.height).toInt().coerceIn(0, frame.height - 1)
        engine?.sendInputEvent(InputEvent.MouseMove(x, y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
    }

    fun sendAbsoluteDragEnd() = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    fun sendRightClick(normalizedX: Float, normalizedY: Float) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = state.latestFrame ?: return@intent
        val x = (normalizedX * frame.width).toInt().coerceIn(0, frame.width - 1)
        val y = (normalizedY * frame.height).toInt().coerceIn(0, frame.height - 1)
        engine?.sendInputEvent(InputEvent.MouseMove(x, y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 1, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 1, pressed = false))
    }

    fun sendMouseScroll(deltaX: Int, deltaY: Int) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        if (deltaX == 0 && deltaY == 0) return@intent
        engine?.sendInputEvent(InputEvent.MouseScroll(deltaX, deltaY))
    }

    fun updateViewportTransform(zoom: Float, panX: Float, panY: Float) = intent {
        reduce {
            state.copy(
                viewportZoom = zoom.coerceIn(1f, 4f),
                viewportPanX = panX,
                viewportPanY = panY,
            )
        }
    }

    fun resetViewportTransform() = intent {
        reduce {
            state.copy(
                viewportZoom = 1f,
                viewportPanX = 0f,
                viewportPanY = 0f,
            )
        }
    }

    fun showDisplayPicker() = intent {
        if (state.displays.size <= 1) return@intent
        reduce { state.copy(displayPickerVisible = true) }
    }

    fun dismissDisplayPicker() = intent {
        reduce { state.copy(displayPickerVisible = false) }
    }

    fun selectDisplay(index: Int) = intent {
        val display = state.displays.find { it.index == index } ?: return@intent
        engine?.selectDisplay(display.index)
        reduce { state.copy(selectedDisplayIndex = display.index, displayPickerVisible = false) }
        postSideEffect(SessionSideEffect.ShowToast("Showing ${display.name}"))
    }

    fun cycleDisplay() = intent {
        val displays = state.displays
        if (displays.isEmpty()) return@intent
        if (displays.size > 2) {
            reduce { state.copy(displayPickerVisible = true) }
            return@intent
        }
        val currentIndex = displays.indexOfFirst { it.index == state.selectedDisplayIndex }.coerceAtLeast(0)
        val next = displays[(currentIndex + 1) % displays.size]
        engine?.selectDisplay(next.index)
        reduce { state.copy(selectedDisplayIndex = next.index) }
        postSideEffect(SessionSideEffect.ShowToast("Showing ${next.name}"))
    }

    fun syncClipboardToHost(text: String) = intent {
        engine?.sendClipboard(ClipboardPayload(text = text))
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Pasted to remote clipboard"))
            }
            ?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Clipboard failed"))
            }
    }

    fun sendFromClipboard() = intent {
        when (val content = readClipboardContent()) {
            is ClipboardContent.Text -> {
                val text = content.value
                if (text.isEmpty()) {
                    notifyClipboardEmpty()
                    return@intent
                }
                lastLocalClipboardSent = text
                engine?.sendPasteText(text)
                    ?.onSuccess {
                        postSideEffect(SessionSideEffect.ShowToast("Pasted to remote"))
                    }
                    ?.onFailure { error ->
                        postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Paste failed"))
                    }
            }
            is ClipboardContent.Image -> {
                stageClipboardImageForTransfer(content).fold(
                    onSuccess = { path ->
                        val fileName = path.substringAfterLast('/').substringAfterLast('\\')
                        engine?.requestFileTransfer(
                            FileTransferRequest(path = path, direction = TransferDirection.UPLOAD),
                        )?.onSuccess {
                            postSideEffect(SessionSideEffect.ShowToast("Sending $fileName…"))
                        }?.onFailure { error ->
                            postSideEffect(
                                SessionSideEffect.ShowToast(error.message ?: "Couldn't send photo"),
                            )
                        }
                    },
                    onFailure = {
                        postSideEffect(
                            SessionSideEffect.ShowToast("Couldn't prepare that photo for sending"),
                        )
                    },
                )
            }
            null -> {
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        "Nothing to send — copy text or a photo on this device first",
                    ),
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
        postSideEffect(SessionSideEffect.ShowToast("File transfer isn't available on this device yet"))
    }

    fun notifyFileStagingFailed() = intent {
        postSideEffect(SessionSideEffect.ShowToast("Couldn't prepare that file for sending"))
    }

    fun openRemoteFinder() = intent {
        interactionLogger.action("screen.session", "finder.open")
        reduce { state.copy(finderVisible = true) }
        loadRemoteFinderPath("")
    }

    fun closeRemoteFinder() = intent {
        interactionLogger.action("sheet.remote_finder", "finder.close")
        reduce {
            state.copy(
                finderVisible = false,
                finderLoading = false,
            )
        }
    }

    fun refreshRemoteFinder() = intent {
        val path = state.finderListing?.currentPath.orEmpty()
        loadRemoteFinderPath(path)
    }

    fun openRemoteFinderPath(path: String) = intent {
        loadRemoteFinderPath(path)
    }

    fun remoteFinderNavigateUp() = intent {
        val parent = state.finderListing?.parentPath ?: return@intent
        loadRemoteFinderPath(parent)
    }

    fun downloadRemoteFinderFile(entry: RemoteFileEntry) = intent {
        if (entry.isDirectory) {
            loadRemoteFinderPath(entry.path)
            return@intent
        }
        engine?.downloadRemoteFile(entry.path)
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Downloading ${entry.name}…"))
            }
            ?.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(error.message ?: "Couldn't download file"),
                )
            }
    }

    fun uploadToRemoteFinderDirectory(localPath: String) = intent {
        if (localPath.isBlank()) {
            postSideEffect(SessionSideEffect.ShowToast("No file selected"))
            return@intent
        }
        val remoteDir = state.finderListing?.currentPath?.takeIf { it.isNotBlank() }
        val fileName = localPath.substringAfterLast('/').substringAfterLast('\\')
        val transfer = if (remoteDir != null) {
            engine?.uploadFileToRemote(localPath, remoteDir)
        } else {
            engine?.requestFileTransfer(
                FileTransferRequest(path = localPath, direction = TransferDirection.UPLOAD),
            )
        }
        transfer
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Uploading $fileName to remote folder…"))
            }
            ?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn't upload file"))
            }
    }

    private fun loadRemoteFinderPath(path: String) = intent {
        val protocolEngine = engine
        if (protocolEngine == null) {
            reduce {
                state.copy(
                    finderLoading = false,
                    finderListing = RemoteDirectoryListing(
                        currentPath = path,
                        error = "Connect to a computer first",
                    ),
                )
            }
            return@intent
        }
        reduce { state.copy(finderLoading = true) }
        protocolEngine.listRemoteDirectory(path)
            .onSuccess { listing ->
                reduce {
                    state.copy(
                        finderListing = listing,
                        finderLoading = false,
                    )
                }
            }
            .onFailure { error ->
                reduce {
                    state.copy(
                        finderLoading = false,
                        finderListing = RemoteDirectoryListing(
                            currentPath = path,
                            error = error.message ?: "Couldn't read remote folder",
                        ),
                    )
                }
            }
    }

    fun uploadFile(path: String) = intent {
        if (path.isBlank()) {
            postSideEffect(SessionSideEffect.ShowToast("No file selected"))
            return@intent
        }
        val fileName = path.substringAfterLast('/').substringAfterLast('\\')
        engine?.requestFileTransfer(
            FileTransferRequest(path = path, direction = TransferDirection.UPLOAD),
        )?.onSuccess {
            postSideEffect(SessionSideEffect.ShowToast("Sending $fileName…"))
        }?.onFailure { error ->
            postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn't send file"))
        }
    }
}

private fun formatFileTransferProgress(progress: FileTransferProgress): String {
    val total = progress.totalBytes
    val transferred = progress.bytesTransferred
    if (total > 0) {
        val percent = (transferred * 100 / total).coerceIn(0, 100)
        return "$percent% · ${formatBytes(transferred)} of ${formatBytes(total)}"
    }
    return formatBytes(transferred)
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}