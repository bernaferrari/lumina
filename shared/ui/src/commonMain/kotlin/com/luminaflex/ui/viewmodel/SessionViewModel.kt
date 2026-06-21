package com.luminaflex.ui.viewmodel

import com.luminaflex.connectivity.ConnectivityManager
import com.luminaflex.domain.model.AdaptiveStreamTuner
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
import com.luminaflex.ui.platform.ClipboardContent
import com.luminaflex.ui.platform.SessionRecorder
import com.luminaflex.ui.platform.readClipboardContent
import com.luminaflex.ui.platform.stageClipboardImageForTransfer
import com.luminaflex.ui.preview.HostPreviewStore
import com.luminaflex.ui.viewmodel.session.SessionConnectCoordinator
import com.luminaflex.connectivity.rdp.isRdpSession
import com.luminaflex.connectivity.vnc.isMacOsVncTarget
import com.luminaflex.connectivity.vnc.isVncSession
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.VncAuthMode
import com.luminaflex.domain.security.CredentialVault
import com.luminaflex.engine.rust.FfiException
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.FileTransferRequest
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.protocol.RemoteFileEntry
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.ui.platform.exportSessionRecording
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.ProtocolEngineFactory
import com.luminaflex.engine.protocol.TransferDirection
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamQualityProfile
import com.luminaflex.domain.model.StreamingSettings
import com.luminaflex.domain.security.CertTrustException
import com.luminaflex.domain.security.CertTrustPolicy
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.platform.stageRelayHostCert
import com.luminaflex.engine.audio.LocalAudioCapture
import com.luminaflex.engine.audio.RemoteAudioPlayer
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.plugins.SessionPluginCoordinator
import kotlinx.coroutines.CoroutineScope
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
    private var adaptiveTuner: AdaptiveStreamTuner? = null
    private var adaptiveQualityEnabled: Boolean = false
    private var lastAdaptiveTuneMs: Long = 0L
    private var pendingNegotiated: NegotiatedSession? = null
    private var pendingVncNegotiated: NegotiatedSession? = null
    private var audioPlaybackEnabled = false
    private val remoteAudioPlayer = RemoteAudioPlayer()
    private val localAudioCapture = LocalAudioCapture()
    private val sessionRecorder = SessionRecorder()
    private var sessionRecordingActive = false
    private val engineObserver = SessionEngineObserver(
        scope = scope,
        pluginCoordinator = pluginCoordinator,
        onMetrics = { metrics -> intent { reduce { state.copy(metrics = metrics) } } },
        onFrame = { frame, presets, resolved ->
            if (sessionRecordingActive) {
                sessionRecorder.recordVideoFrame(frame)
            }
            intent {
                reduce {
                    state.copy(
                        latestFrame = frame,
                        availableViewportPresets = presets,
                        viewportPreset = resolved,
                    )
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
            if (sessionRecordingActive) {
                sessionRecorder.recordAudioFrame(frame)
            }
            if (audioPlaybackEnabled) {
                remoteAudioPlayer.playPcm(frame.samples, frame.sampleRate, frame.channels)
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
            val message = error.message ?: "Couldn't connect. Check that the other device is online."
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
            val message = error.message ?: "Couldn't connect. Check that the other device is online."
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
        adaptiveQualityEnabled = streaming.adaptiveQuality && !protocolBridgeSession
        adaptiveTuner = if (streaming.adaptiveQuality && !protocolBridgeSession) {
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
            audioPlaybackEnabled = false
            sessionRecordingActive = false
            pluginCoordinator.onSessionConnected(negotiated.sessionId)
            engineObserver.observe(
                protocolEngine = protocolEngine,
                adaptiveQualityEnabled = adaptiveQualityEnabled,
                adaptiveTuner = adaptiveTuner,
                lastAdaptiveTuneMsProvider = { lastAdaptiveTuneMs },
                lastAdaptiveTuneMsUpdater = { lastAdaptiveTuneMs = it },
                currentViewportPreset = { state.viewportPreset },
                onStreamQualityLabel = { label ->
                    intent { reduce { state.copy(streamQualityLabel = label) } }
                },
            )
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
            scheduleAutoReconnect(message)
        }
        pendingNegotiated = null
        pendingVncNegotiated = null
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
                reduce {
                    state.copy(
                        connectionStatus = ConnectionStatus.RECONNECTING,
                        errorMessage = null,
                        latestFrame = null,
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
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                errorMessage = null,
                latestFrame = null,
            )
        }
        connect(hostId, profile)
    }

    fun disconnect() = intent {
        val hostId = state.hostId
        val frame = state.latestFrame
        interactionLogger.action("screen.session", "session.disconnect", mapOf("host_id" to hostId))
        engineObserver.stopClipboardSync()
        audioPlaybackEnabled = false
        remoteAudioPlayer.stop()
        localAudioCapture.stop()
        if (sessionRecordingActive) {
            val path = sessionRecorder.stop()
            sessionRecordingActive = false
            val exported = path?.let { exportSessionRecording(it) }
            when {
                exported != null -> postSideEffect(SessionSideEffect.ShowToast("Session exported to $exported"))
                path != null -> postSideEffect(SessionSideEffect.ShowToast("Session saved to $path"))
            }
        }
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
        if (!state.collaborationSupported) {
            postSideEffect(SessionSideEffect.ShowToast("Together mode isn't available for this session"))
            return@intent
        }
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
        if (!state.audioSupported) return@intent
        val enabled = !state.audioEnabled
        interactionLogger.action("screen.session", "audio.toggle", mapOf("enabled" to enabled.toString()))
        audioPlaybackEnabled = enabled
        if (enabled) {
            remoteAudioPlayer.start(48_000, 2)
            engine?.startAudio()
            startMicCaptureIfNeeded()
        } else {
            remoteAudioPlayer.stop()
            localAudioCapture.stop()
            engine?.stopAudio()
        }
        reduce { state.copy(audioEnabled = enabled) }
    }

    fun toggleRecording() = intent {
        if (!state.recordingSupported) return@intent
        val enabled = !state.recordingEnabled
        sessionRecordingActive = enabled
        if (enabled) {
            sessionRecorder.start(state.hostId.ifBlank { "session" })
            val message = if (state.partialRecording) {
                "Recording started (video only)"
            } else {
                "Recording started"
            }
            postSideEffect(SessionSideEffect.ShowToast(message))
        } else {
            val path = sessionRecorder.stop()
            val exported = path?.let { exportSessionRecording(it) }
            postSideEffect(
                SessionSideEffect.ShowToast(
                    when {
                        exported != null -> "Recording exported to $exported"
                        path != null -> "Recording saved to $path"
                        else -> "Recording stopped"
                    },
                ),
            )
        }
        reduce { state.copy(recordingEnabled = enabled) }
    }

    fun sendRemoteSpecialKey(key: RemoteSpecialKey) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val code = key.resolvedKeyCode(state.isVncSession)
        if (code == 0) return@intent
        engine?.sendInputEvent(InputEvent.Key(keyCode = code, pressed = true))
        engine?.sendInputEvent(InputEvent.Key(keyCode = code, pressed = false))
    }

    fun sendRemoteKey(keyCode: Int) = intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED || state.watchOnlyMode) return@intent
        val code = RemoteSpecialKey(label = "", keyCode = keyCode).resolvedKeyCode(state.isVncSession)
        if (code == 0) return@intent
        engine?.sendInputEvent(InputEvent.Key(keyCode = code, pressed = true))
        engine?.sendInputEvent(InputEvent.Key(keyCode = code, pressed = false))
    }

    private fun startMicCaptureIfNeeded() {
        localAudioCapture.stop()
        localAudioCapture.start(48_000, 1) { pcm ->
            scope.launch {
                engine?.sendAudioFrame(
                    com.luminaflex.engine.protocol.AudioFrame(
                        samples = pcm,
                        sampleRate = 48_000,
                        channels = 1,
                        timestampUs = 0L,
                    ),
                )
            }
        }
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
                touchBarSheetVisible = if (watchOnly) false else state.touchBarSheetVisible,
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