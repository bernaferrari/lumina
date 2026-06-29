package com.luminaflex.ui.viewmodel

import com.luminaflex.connectivity.ConnectivityManager
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.model.RemotePointerMode
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.ui.components.RemoteSpecialKey
import com.luminaflex.ui.components.RemoteTextDeliveryMode
import com.luminaflex.ui.components.resolvedKeyCode
import com.luminaflex.ui.platform.isSessionRecordingExportSupported
import com.luminaflex.ui.preview.HostPreviewStore
import com.luminaflex.ui.viewmodel.session.SessionConnectCoordinator
import com.luminaflex.ui.viewmodel.session.SessionInputActions
import com.luminaflex.ui.viewmodel.session.SessionMediaServices
import com.luminaflex.ui.viewmodel.session.SessionRemoteIo
import com.luminaflex.connectivity.rdp.isRdpSession
import com.luminaflex.connectivity.vnc.isMacOsVncTarget
import com.luminaflex.connectivity.vnc.isVncSession
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.VncAuthMode
import com.luminaflex.domain.security.CredentialVault
import com.luminaflex.domain.security.SessionPermissions
import com.luminaflex.engine.rust.FfiException
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.protocol.ChatMessage
import com.luminaflex.engine.protocol.RemoteFileEntry
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.ProtocolEngineFactory
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamQualityProfile
import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.domain.security.CertTrustException
import com.luminaflex.domain.security.CertTrustPolicy
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.platform.stageRelayHostCert
import com.luminaflex.engine.quality.AdaptiveQualityController
import com.luminaflex.engine.quality.AdaptiveQualityLevel
import com.luminaflex.engine.quality.QualityPreset
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.plugins.SessionPluginCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.koin.core.annotation.Factory
import org.koin.core.annotation.Named
import org.orbitmvi.orbit.container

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
    @Named("main") private val scope: CoroutineScope,
) : ContainerHost<SessionUiState, SessionSideEffect> {

    override val container: Container<SessionUiState, SessionSideEffect> =
        scope.container(SessionUiState())

    /**
     * High-frequency frame side-channel. Decoded video frames (up to 60fps) bypass
     * the Orbit intent queue and [SessionUiState] entirely and are emitted here, so a
     * new frame never recomposes the toolbar/status/input handlers — only
     * `RemoteDesktopCanvas` observes this flow. Keeping frames off the Orbit queue
     * also stops frame decoding from contending with input intents, which are
     * serialized through that queue.
     */
    private val frameSink = MutableStateFlow<VideoFrame?>(null)
    val frameFlow: StateFlow<VideoFrame?> = frameSink.asStateFlow()

    /** Last viewport presets/preset delivered with a frame, used to skip no-op reduces. */
    private var lastFramePresets: List<ViewportPreset>? = null
    private var lastFrameViewport: ViewportPreset? = null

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
    private var autoReconnectAttempted = false
    private var adaptiveQuality: AdaptiveQualityController? = null
    private var adaptiveQualityLevelJob: Job? = null
    private val _adaptiveQualityLevel = MutableStateFlow(AdaptiveQualityLevel.EXCELLENT)
    /** Current adaptive quality rung (EXCELLENT→CRITICAL), driven by [AdaptiveQualityController]. */
    val adaptiveQualityLevel: StateFlow<AdaptiveQualityLevel> = _adaptiveQualityLevel.asStateFlow()
    private val _qualityPreset = MutableStateFlow(QualityPreset.AUTO)
    /** User-selected preset. AUTO adapts to the network; the others freeze the level. */
    val qualityPreset: StateFlow<QualityPreset> = _qualityPreset.asStateFlow()
    private var pendingNegotiated: NegotiatedSession? = null
    private var pendingVncNegotiated: NegotiatedSession? = null
    private val engineObserver = SessionEngineObserver(
        scope = scope,
        pluginCoordinator = pluginCoordinator,
        onMetrics = { metrics ->
            adaptiveQuality?.updateMetrics(metrics)
            intent { reduce { state.copy(metrics = metrics) } }
        },
        onFrame = { frame, presets, resolved ->
            sessionMedia.maybeRecordVideoFrame(frame)
            // Frames bypass the Orbit intent queue: they're high-frequency (up to 60fps)
            // and must not contend with input intents. Only RemoteDesktopCanvas observes
            // frameFlow, so chrome (toolbar/status) never recomposes on a new frame.
            frameSink.value = frame
            // Viewport/display presets change rarely (only on a resolution change), so only
            // enqueue a reduce when they actually differ — keeps frames off the intent queue.
            if (presets != lastFramePresets || resolved != lastFrameViewport) {
                lastFramePresets = presets
                lastFrameViewport = resolved
                intent {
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
                    state.copy(
                        displays = displays,
                        selectedDisplayIndex = displays.firstOrNull()?.index ?: 0,
                    )
                }
            }
        },
        onClipboardPreview = { preview, showToast ->
            intent {
                reduce { state.copy(clipboardPreview = preview) }
                if (showToast) {
                    postSideEffect(SessionSideEffect.ShowToast("Clipboard synced from remote"))
                }
            }
        },
        onFileTransfer = { status, progress ->
            intent {
                reduce {
                    state.copy(
                        fileTransferStatus = status,
                        fileTransferProgress = progress,
                    )
                }
            }
        },
        onCollabCursor = { cursor ->
            intent {
                reduce {
                    val updated = if (cursor.active) {
                        state.collaboratorCursors + (cursor.participantId to cursor)
                    } else {
                        state.collaboratorCursors - cursor.participantId
                    }
                    state.copy(collaboratorCursors = updated)
                }
            }
        },
        onClipboardSyncActive = { active ->
            intent { reduce { state.copy(clipboardSyncActive = active) } }
        },
        onRemoteAudio = { frame ->
            sessionMedia.maybeRecordAudioFrame(frame)
            sessionMedia.playRemoteAudio(frame)
        },
        onChat = { message ->
            intent {
                reduce {
                    state.copy(chatMessages = state.chatMessages + message)
                }
            }
        },
    )

    fun connect(hostId: String, profile: ConnectionProfile? = null) = intent {
        autoReconnectAttempted = false
        if (state.connectionStatus == ConnectionStatus.CONNECTING ||
            state.connectionStatus == ConnectionStatus.NEGOTIATING ||
            state.connectionStatus == ConnectionStatus.CONNECTED
        ) {
            return@intent
        }

        val resolvedProfile = profile ?: sessionConnect.resolveProfile(hostId)
        lastProfile = resolvedProfile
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
            )
        }
        pluginCoordinator.ensureBuiltins()

        val streaming = config.streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        val vncPassword = sessionConnect.vncPassword(hostId)
        val rdpPassword = if (rdpCandidate) sessionConnect.rdpPassword(hostId) else null
        if (vncCandidate && vncPassword.isNullOrBlank() && resolvedProfile.vncAuthMode != VncAuthMode.NONE) {
            reduce {
                state.copy(
                    connectionStatus = ConnectionStatus.NEGOTIATING,
                    pendingVncAuth = PendingVncAuth(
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
                    pendingRdpAuth = PendingRdpAuth(
                        hostId = hostId,
                        displayName = displayName,
                        username = resolvedProfile.rdpUsername,
                        domain = resolvedProfile.rdpDomain,
                    ),
                )
            }
            return@intent
        }
        val negotiated = try {
            sessionConnect.negotiateConnect(
                profile = resolvedProfile,
                config = config,
                vncPassword = vncPassword,
                rdpPassword = rdpPassword,
            )
        } catch (error: Exception) {
            val message = classifyConnectionError(error)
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

        if (negotiated.agreed.e2ee && negotiated.agreed.transport != TransportType.VNC) {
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
            } catch (error: CertTrustException) {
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

        pendingVncNegotiated = negotiated
        openProtocolConnection(
            hostId = hostId,
            profile = resolvedProfile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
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
        val negotiated = try {
            sessionConnect.negotiateConnect(
                profile = profile.copy(
                    vncUsername = username ?: profile.vncUsername,
                ),
                config = config,
                vncPassword = password,
            )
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
        postSideEffect(SessionSideEffect.ShowToast("Connection cancelled."))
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
        val negotiated = try {
            sessionConnect.negotiateConnect(
                profile = profile.copy(
                    rdpUsername = username,
                    rdpDomain = domain,
                ),
                config = config,
                rdpPassword = password,
            )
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
            credentialVault.saveRdpPassword(pending.hostId, pending.displayName, password)
        }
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
        postSideEffect(SessionSideEffect.ShowToast("Connection cancelled."))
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

        val vncSession = negotiated.agreed.transport == TransportType.VNC
        val rdpSession = negotiated.agreed.transport == TransportType.RDP
        val protocolBridgeSession = vncSession || rdpSession
        reduce {
            state.copy(
                isVncSession = vncSession,
                isRdpSession = rdpSession,
                vncSftpAvailable = vncSession && negotiated.sshTunnel != null,
                rdpSftpAvailable = rdpSession && negotiated.sshTunnel != null,
            )
        }
        val colorSpace = qualityProfile.colorSpace.name
        val adaptiveActive = setupAdaptiveQuality(
            protocolEngine = protocolEngine,
            colorSpace = colorSpace,
            adaptiveEnabled = streaming.adaptiveQuality && !protocolBridgeSession,
        )
        reduce { state.copy(adaptiveQualityActive = adaptiveActive) }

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
            negotiated.vncPassword?.let { savedPassword ->
                scope.launch {
                    credentialVault.saveVncPassword(
                        hostId = hostId,
                        displayName = state.hostDisplayName,
                        password = savedPassword,
                    )
                }
            }
            val bridgeRecording = protocolBridgeSession && isSessionRecordingExportSupported()
            reduce {
                state.copy(
                    connectionStatus = ConnectionStatus.CONNECTED,
                    collaborationSupported = negotiated.agreed.collaboration && !protocolBridgeSession,
                    collaborationEnabled = false,
                    audioSupported = (negotiated.agreed.bidirectionalAudio && !protocolBridgeSession) ||
                        rdpSession,
                    audioEnabled = false,
                    recordingSupported = if (protocolBridgeSession) {
                        bridgeRecording
                    } else {
                        negotiated.agreed.recording
                    },
                    partialRecording = protocolBridgeSession,
                    recordingEnabled = false,
                    curtainMode = false,
                )
            }
            pluginCoordinator.onSessionConnected(negotiated.sessionId)
            engineObserver.observe(
                protocolEngine = protocolEngine,
                currentViewportPreset = { state.viewportPreset },
            )
            // A manual preset freezes the stream at its fixed level; apply it on connect so
            // it takes effect immediately. AUTO adapts up/down from the negotiated config.
            adaptiveQuality?.let { controller ->
                if (controller.currentPreset() != QualityPreset.AUTO) {
                    val level = controller.level.value
                    scope.launch {
                        protocolEngine.sendStreamConfig(
                            maxWidth = level.width,
                            maxHeight = level.height,
                            bitrateKbps = level.bitrateKbps,
                            maxFps = level.maxFps,
                            colorSpace = colorSpace,
                        )
                    }
                }
            }
        }.onFailure { error ->
            if (vncSession && isVncAuthFailure(error)) {
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.NEGOTIATING,
                        errorMessage = null,
                        pendingVncAuth = PendingVncAuth(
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
            scheduleAutoReconnect(message)
        }
        pendingNegotiated = null
        pendingVncNegotiated = null
    }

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
        colorSpace: String,
        adaptiveEnabled: Boolean,
    ): Boolean {
        adaptiveQualityLevelJob?.cancel()
        adaptiveQuality = null
        if (!adaptiveEnabled) return false
        val controller = AdaptiveQualityController(
            initialPreset = _qualityPreset.value,
            onConfigChange = { bitrateKbps, maxFps, maxWidth, maxHeight ->
                scope.launch {
                    protocolEngine.sendStreamConfig(
                        maxWidth = maxWidth,
                        maxHeight = maxHeight,
                        bitrateKbps = bitrateKbps,
                        maxFps = maxFps,
                        colorSpace = colorSpace,
                    )
                }
            },
        )
        adaptiveQuality = controller
        adaptiveQualityLevelJob = scope.launch {
            controller.level.collect { level ->
                _adaptiveQualityLevel.value = level
                intent {
                    reduce { state.copy(streamQualityLabel = qualityLabel(controller.currentPreset(), level)) }
                }
            }
        }
        return true
    }

    private fun qualityLabel(preset: QualityPreset, level: AdaptiveQualityLevel): String {
        val dims = "${level.width}×${level.height}"
        val mode = when (preset) {
            QualityPreset.AUTO -> "Auto"
            QualityPreset.QUALITY -> "Quality"
            QualityPreset.BALANCED -> "Balanced"
            QualityPreset.LOW_BANDWIDTH -> "Data Saver"
        }
        return if (preset == QualityPreset.AUTO) "$mode · ${level.name} ($dims)" else "$mode · $dims"
    }



    private fun scheduleAutoReconnect(message: String) {
        if (autoReconnectAttempted) return
        scope.launch {
            val config = configRepository.getConfig()
            if (!sessionConnect.shouldAutoReconnect(config, message)) return@launch
            autoReconnectAttempted = true
            kotlinx.coroutines.delay(2_000)
            val hostId = container.stateFlow.value.hostId
            val profile = lastProfile ?: return@launch
            intent {
                frameSink.value = null
                lastFramePresets = null
                lastFrameViewport = null
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.RECONNECTING,
                        errorMessage = null,
                    )
                }
            }
            engine?.disconnect()
            engine = null
            connect(hostId, profile)
        }
    }


    private fun isVncAuthFailure(error: Throwable): Boolean {
        if (error is FfiException && error.code == "ConnectionFailed") return true
        val message = error.message?.lowercase().orEmpty()
        return message.contains("auth") ||
            message.contains("password") ||
            message.contains("connection failed")
    }

    fun retryConnect() = intent {
        autoReconnectAttempted = true
        val hostId = state.hostId
        val profile = lastProfile ?: return@intent
        engine?.disconnect()
        engine = null
        frameSink.value = null
        lastFramePresets = null
        lastFrameViewport = null
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                errorMessage = null,
            )
        }
        connect(hostId, profile)
    }

    fun disconnect() = intent {
        val hostId = state.hostId
        val frame = frameSink.value
        frameSink.value = null
        lastFramePresets = null
        lastFrameViewport = null
        interactionLogger.action("screen.session", "session.disconnect", mapOf("host_id" to hostId))
        engineObserver.stopClipboardSync()
        if (sessionMedia.sessionRecordingActive) {
            val stop = sessionMedia.stopRecording()
            when {
                stop.exportedPath != null ->
                    postSideEffect(SessionSideEffect.ShowToast("Session exported to ${stop.exportedPath}"))
                stop.path != null ->
                    postSideEffect(SessionSideEffect.ShowToast("Session saved to ${stop.path}"))
            }
        }
        sessionMedia.stopAll(engine)
        adaptiveQualityLevelJob?.cancel()
        adaptiveQualityLevelJob = null
        adaptiveQuality = null
        _adaptiveQualityLevel.value = AdaptiveQualityLevel.EXCELLENT
        engine?.disconnect()
        engine = null
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                viewportPresetBarVisible = false,
                curtainMode = false,
                clipboardSyncActive = false,
                clipboardPreview = null,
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
        val streamFrame = frameSink.value?.let { it.width to it.height }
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

    fun toggleToolbar() = intent {
        reduce { state.copy(toolbarVisible = !state.toolbarVisible) }
    }

    fun toggleCurtainMode() = intent {
        val enabled = !state.curtainMode
        interactionLogger.action("screen.session", "curtain.toggle", mapOf("enabled" to enabled.toString()))
        sessionMedia.sendCurtain(engine, enabled)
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
        if (!state.collaborationSupported) {
            postSideEffect(SessionSideEffect.ShowToast("Together mode isn't available for this session"))
            return@intent
        }
        val enabled = !state.collaborationEnabled
        interactionLogger.action("screen.session", "collaboration.toggle", mapOf("enabled" to enabled.toString()))
        if (enabled) {
            sessionMedia.sendCollabCursor(engine, state.trackpadCursorX, state.trackpadCursorY, active = true)
        } else {
            sessionMedia.sendCollabCursor(engine, 0f, 0f, active = false)
            reduce { state.copy(collaboratorCursors = emptyMap()) }
        }
        reduce { state.copy(collaborationEnabled = enabled) }
        val message = if (enabled) "Together mode on" else "Together mode off"
        postSideEffect(SessionSideEffect.ShowToast(message))
    }

    fun toggleAudio() = intent {
        if (!state.audioSupported) return@intent
        val enabled = !state.audioEnabled
        interactionLogger.action("screen.session", "audio.toggle", mapOf("enabled" to enabled.toString()))
        sessionMedia.setAudioEnabled(enabled, engine)
        reduce { state.copy(audioEnabled = enabled) }
    }

    fun toggleRecording() = intent {
        if (!state.recordingSupported) return@intent
        val enabled = !state.recordingEnabled
        if (enabled) {
            sessionMedia.startRecording(state.hostId)
            postSideEffect(
                SessionSideEffect.ShowToast(
                    sessionMedia.recordingToastMessage(state.partialRecording, starting = true),
                ),
            )
        } else {
            val stop = sessionMedia.stopRecording()
            postSideEffect(
                SessionSideEffect.ShowToast(
                    sessionMedia.recordingToastMessage(state.partialRecording, starting = false, stop = stop),
                ),
            )
        }
        reduce { state.copy(recordingEnabled = enabled) }
    }

    fun sendRemoteSpecialKey(key: RemoteSpecialKey) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendSpecialKey(engine, key, state.isVncSession, state.permissions)
    }

    fun sendRemoteKey(keyCode: Int) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendKeyCode(engine, keyCode, state.isVncSession, state.permissions)
    }

    fun reportCursor(x: Float, y: Float, active: Boolean) = intent {
        if (!state.collaborationEnabled) return@intent
        sessionMedia.sendCollabCursor(engine, x, y, active)
    }

    fun toggleWatchOnlyMode() = intent {
        val watchOnly = !state.watchOnlyMode
        interactionLogger.action("screen.session", "watch_only.toggle", mapOf("enabled" to watchOnly.toString()))
        reduce {
            state.copy(
                watchOnlyMode = watchOnly,
                permissions = if (watchOnly) SessionPermissions.WatchOnly else SessionPermissions.FullControl,
                keyboardSheetVisible = if (watchOnly) false else state.keyboardSheetVisible,
                touchBarSheetVisible = if (watchOnly) false else state.touchBarSheetVisible,
            )
        }
        if (watchOnly) {
            postSideEffect(SessionSideEffect.ShowToast("Watch only — your touches won't move the remote mouse"))
        }
    }

    /**
     * Toggle a single flag on the viewer-side permission profile (Settings).
     * Watch-only is owned by [toggleWatchOnlyMode]; while active the fine-grained
     * toggles are disabled in the UI.
     */
    fun updatePermission(transform: (SessionPermissions) -> SessionPermissions) = intent {
        reduce { state.copy(permissions = transform(state.permissions)) }
    }

    /**
     * Send whiteboard/annotation strokes to the host for relay to other viewers.
     * [pathsJson] is a JSON array of WhiteboardPath objects. Annotations are
     * viewer-local overlays, so this is allowed regardless of input permissions.
     */
    fun sendWhiteboard(pathsJson: String) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        runCatching { rustBridge.sendWhiteboard(pathsJson) }
    }
    /** Toggle the transparent annotation overlay over the stream. */
    fun toggleAnnotationMode() = intent {
        reduce { state.copy(annotationMode = !state.annotationMode) }
    }

    // ── Chat ───────────────────────────────────────────────────────────────────
    fun toggleChat() = intent {
        reduce { state.copy(chatVisible = !state.chatVisible) }
    }

    fun sendChatMessage(text: String) = intent {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        reduce {
            state.copy(
                chatMessages = state.chatMessages + ChatMessage(
                    text = trimmed,
                    fromHost = false,
                    timestampMs = kotlin.time.Clock.System.now().toEpochMilliseconds(),
                ),
            )
        }
        runCatching { rustBridge.sendChat(trimmed) }
    }

    // ── Screenshot ──────────────────────────────────────────────────────────────
    fun takeScreenshot() = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.screenshotBusy) return@intent
        reduce { state.copy(screenshotBusy = true) }
        val saved = runCatching {
            val frame = rustBridge.captureScreenshot()
            com.luminaflex.ui.platform.saveScreenshotPng(
                width = frame.width,
                height = frame.height,
                rgba = frame.data,
                stride = frame.stride,
            )
        }.getOrNull()
        reduce { state.copy(screenshotBusy = false) }
        postSideEffect(
            SessionSideEffect.ShowToast(saved?.let { "Saved screenshot to $it" } ?: "Couldn't capture screenshot"),
        )
    }

    // ── Switch sides ────────────────────────────────────────────────────────────
    fun switchSides() = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        runCatching { rustBridge.requestSwitchSides() }
    }

    // ── Reverse scroll ──────────────────────────────────────────────────────────
    fun toggleReverseScroll() = intent {
        val enabled = !state.reverseScroll
        reduce { state.copy(reverseScroll = enabled) }
        if (state.connectionStatus == ConnectionStatus.CONNECTED) {
            runCatching { rustBridge.setReverseScroll(enabled) }
        }
    }

    // ── TCP tunnels ─────────────────────────────────────────────────────────────
    fun toggleTunnelSheet() = intent {
        val visible = !state.tunnelSheetVisible
        reduce { state.copy(tunnelSheetVisible = visible) }
        if (visible && state.connectionStatus == ConnectionStatus.CONNECTED) refreshTunnels()
    }

    fun refreshTunnels() = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        val active = runCatching { rustBridge.tcpTunnelList() }.getOrDefault(emptyList())
        reduce { state.copy(tunnels = active) }
    }

    fun openTunnel(localPort: Int) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        runCatching { rustBridge.tcpTunnelOpen(localPort) }
        refreshTunnels()
    }

    fun closeTunnel(tunnelId: String) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED) return@intent
        runCatching { rustBridge.tcpTunnelClose(tunnelId) }
        refreshTunnels()
    }

    fun sendRemoteInput(event: InputEvent) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendEvent(engine, event, state.permissions)
    }

    fun sendAbsoluteTap(normalizedX: Float, normalizedY: Float) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = frameSink.value ?: return@intent
        sessionInput.sendAbsoluteTap(engine, frame, normalizedX, normalizedY, state.permissions)
    }

    fun sendTrackpadTap() = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = frameSink.value ?: return@intent
        sessionInput.sendTrackpadTap(engine, frame, state.trackpadCursorX, state.trackpadCursorY, state.permissions)
    }

    fun sendTrackpadDrag(
        deltaX: Float,
        deltaY: Float,
        canvasWidth: Float,
        canvasHeight: Float,
    ) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = frameSink.value ?: return@intent
        val drag = sessionInput.trackpadDragResult(
            cursorX = state.trackpadCursorX,
            cursorY = state.trackpadCursorY,
            deltaX = deltaX,
            deltaY = deltaY,
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            frame = frame,
        ) ?: return@intent
        val (point, norm) = drag
        reduce {
            state.copy(
                trackpadCursorX = norm.first,
                trackpadCursorY = norm.second,
            )
        }
        sessionInput.sendEvent(engine, InputEvent.MouseMove(point.x, point.y), state.permissions)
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
        sessionInput.sendText(engine, text, mode, state.permissions)?.onSuccess {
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
        val frame = frameSink.value ?: return@intent
        sessionInput.sendAbsoluteMove(engine, frame, normalizedX, normalizedY, state.permissions)
    }

    fun sendAbsoluteDragStart(normalizedX: Float, normalizedY: Float) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = frameSink.value ?: return@intent
        sessionInput.sendAbsoluteDragStart(engine, frame, normalizedX, normalizedY, state.permissions)
    }

    fun sendAbsoluteDragEnd() = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendAbsoluteDragEnd(engine, state.permissions)
    }

    fun sendRightClick(normalizedX: Float, normalizedY: Float) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val frame = frameSink.value ?: return@intent
        sessionInput.sendRightClick(engine, frame, normalizedX, normalizedY, state.permissions)
    }

    fun sendMouseScroll(deltaX: Int, deltaY: Int) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        sessionInput.sendScroll(engine, deltaX, deltaY, state.permissions)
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
        when (val outcome = sessionRemoteIo.sendClipboardToHost(engine, state.permissions)) {
            SessionRemoteIo.ClipboardSendOutcome.Empty -> notifyClipboardEmpty()
            is SessionRemoteIo.ClipboardSendOutcome.TextPaste -> {
                outcome.result
                    ?.onSuccess { postSideEffect(SessionSideEffect.ShowToast("Pasted to remote")) }
                    ?.onFailure { error ->
                        postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Paste failed"))
                    }
            }
            is SessionRemoteIo.ClipboardSendOutcome.ImageTransfer -> {
                outcome.result
                    ?.onSuccess {
                        postSideEffect(SessionSideEffect.ShowToast("Sending ${outcome.fileName}…"))
                    }
                    ?.onFailure { error ->
                        postSideEffect(
                            SessionSideEffect.ShowToast(error.message ?: "Couldn't send photo"),
                        )
                    }
            }
            SessionRemoteIo.ClipboardSendOutcome.ImageStageFailed -> {
                postSideEffect(
                    SessionSideEffect.ShowToast("Couldn't prepare that photo for sending"),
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
        sessionRemoteIo.downloadFile(engine, entry, state.permissions)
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
        val fileName = sessionRemoteIo.fileNameOf(localPath)
        sessionRemoteIo.uploadToFinder(engine, localPath, remoteDir, state.permissions)
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Uploading $fileName to remote folder…"))
            }
            ?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn't upload file"))
            }
    }

    private fun loadRemoteFinderPath(path: String) = intent {
        reduce { state.copy(finderLoading = true) }
        sessionRemoteIo.listDirectory(engine, path, state.permissions)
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
        val fileName = sessionRemoteIo.fileNameOf(path)
        sessionRemoteIo.uploadFile(engine, path, state.permissions)
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Sending $fileName…"))
            }
            ?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn't send file"))
            }
    }
}

/**
 * User-friendly connection-failure copy. Maps opaque transport / Rust errors to a
 * small set of actionable messages surfaced via [SessionUiState.errorMessage].
 */
internal fun classifyConnectionError(error: Throwable): String {
    val text = error.message?.lowercase().orEmpty()
    // Auth/credential failures first — they read like "couldn't connect" but the
    // fix is the password, not the network.
    if (text.contains("auth") || text.contains("password") || text.contains("credential") ||
        text.contains("unauthorized") || text.contains("forbidden")
    ) {
        return ConnectionErrorMessages.AUTH_FAILED
    }
    return when {
        text.contains("relay") || text.contains("502") || text.contains("503") || text.contains("504") ->
            ConnectionErrorMessages.RELAY_ERROR
        text.contains("timeout") || text.contains("timed out") || text.contains("deadline") ||
            text.contains("expired") ->
            ConnectionErrorMessages.NETWORK_TIMEOUT
        text.contains("refused") || text.contains("reset by peer") || text.contains("connection reset") ->
            ConnectionErrorMessages.CONNECTION_REFUSED
        text.contains("not found") || text.contains("no such host") || text.contains("unknown host") ||
            text.contains("name resolution") || text.contains("unable to resolve") ->
            ConnectionErrorMessages.HOST_NOT_FOUND
        else -> ConnectionErrorMessages.GENERIC
    }
}

internal object ConnectionErrorMessages {
    const val HOST_NOT_FOUND = "Host not found — check the address and try again"
    const val CONNECTION_REFUSED = "Connection refused — is LuminaFlex running on the remote computer?"
    const val AUTH_FAILED = "Authentication failed — check your password"
    const val NETWORK_TIMEOUT = "Network timeout — check your internet connection"
    const val RELAY_ERROR = "Relay error — the relay server may be down. Try again later."
    const val GENERIC = "Couldn't connect. Check that the other device is online."
}