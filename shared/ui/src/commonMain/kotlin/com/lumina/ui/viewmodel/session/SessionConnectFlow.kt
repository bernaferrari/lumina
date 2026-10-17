package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.rdp.isRdpSession
import com.lumina.connectivity.vnc.isMacOsVncTarget
import com.lumina.connectivity.vnc.isVncSession
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.PairingAuthorityKind
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.StreamQualityProfile
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.StreamingSettings
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.model.VncAuthMode
import com.lumina.domain.model.companionDeckLayout
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.platform.resolveHostCertPath
import com.lumina.engine.platform.stageRelayHostCert
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.eventlog.InteractionLogger
import com.lumina.plugins.SessionPluginCoordinator
import com.lumina.ui.platform.isSessionRecordingExportSupported
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.viewmodel.NOT_PAIRED_MESSAGE
import com.lumina.ui.viewmodel.PendingCertTrust
import com.lumina.ui.viewmodel.PendingRdpAuth
import com.lumina.ui.viewmodel.PendingVncAuth
import com.lumina.ui.viewmodel.SessionEngineObserver
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.classifyConnectionError
import com.lumina.ui.viewmodel.nextSunshineVideoEnabled
import com.lumina.ui.viewmodel.plainSunshineCandidate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Opens a session: resolves the profile, asks for VNC/RDP credentials or
 * certificate trust when needed, negotiates, and brings up the protocol
 * engine. Every step re-checks that its attempt still owns the session
 * ([SessionConnectionAttempts]) before publishing, so a replaced or cancelled
 * attempt never surfaces.
 */
internal class SessionConnectFlow(
    private val host: SessionHost,
    private val runtime: SessionRuntime,
    private val attempts: SessionConnectionAttempts,
    private val sessionConnect: SessionConnectCoordinator,
    private val connectivity: ConnectivityManager,
    private val engineFactory: ProtocolEngineFactory,
    private val pluginCoordinator: SessionPluginCoordinator,
    private val configRepository: ConfigRepository,
    private val interactionLogger: InteractionLogger,
    private val rustBridge: RustEngineBridge,
    private val credentialVault: CredentialVault,
    private val engineObserver: () -> SessionEngineObserver,
    private val adaptiveQuality: SessionAdaptiveQuality,
    private val videoHealth: SessionVideoHealthWatch,
    private val sunshine: () -> SunshineSessionOrchestrator,
    private val companion: () -> SessionCompanionController,
    private val features: () -> SessionFeatureController,
    private val finder: () -> SessionFinderController,
    private val accessAsk: SessionAccessAsk,
    private val resetPointer: () -> Unit,
    private val scheduleAutoReconnect: (String) -> Unit,
) {
    private var pendingNegotiated: NegotiatedSession? = null
    private var pendingVncNegotiated: NegotiatedSession? = null

    fun connect(hostId: String, profile: ConnectionProfile?, companionMode: Boolean, launchCredential: SessionLaunchCredential?): Job {
        attempts.activeConnectJob?.takeIf { it.isActive }?.let { return it }
        attempts.retire()
        attempts.reconnectGeneration++
        attempts.automaticConnectOwner = null
        attempts.deferredConnectionEvent = null
        attempts.lastAutoReconnectMessage = null
        attempts.lastAutoReconnectConfig = null
        return attempts.trackConnectJob(connectInternal(hostId, profile, companionMode, launchCredential?.consume(hostId)))
    }

    fun connectInternal(
        hostId: String,
        profile: ConnectionProfile? = null,
        companionMode: Boolean = false,
        launchCredential: SessionLaunchCredential.Value? = null,
        allowFromDisconnected: Boolean = false,
        automaticOwner: SessionConnectionAttempts.AutomaticReconnectOwner? = null,
    ): Job = host.intent {
        if (runtime.closed || !attempts.automaticConnectAllowed(automaticOwner)) return@intent
        // Manual connect / first connect resets the auto-reconnect budget.
        // Reconnect attempts pass through here too — only clear when not already reconnecting.
        if (state.connection.connectionStatus != ConnectionStatus.RECONNECTING) {
            attempts.autoReconnectAttempts = 0
        }
        if (state.connection.connectionStatus == ConnectionStatus.CONNECTING ||
            state.connection.connectionStatus == ConnectionStatus.NEGOTIATING ||
            state.connection.connectionStatus == ConnectionStatus.CONNECTED
        ) {
            return@intent
        }
        // A finished session stays finished: only the explicit retry path and the
        // auto-reconnect chain may reconnect from DISCONNECTED. A blank stored
        // host or a different host is a new session, not a resurrection.
        if (state.connection.connectionStatus == ConnectionStatus.DISCONNECTED &&
            !allowFromDisconnected &&
            state.connection.hostId == hostId
        ) {
            return@intent
        }
        automaticOwner?.let { attempts.autoReconnectAttempts = it.attempt + 1 }
        val videoAddress = sunshineAddressOf(hostId)
            ?: plainSunshineCandidate(hostId).takeIf { profile == null && launchCredential == null }
        val pairedHost = videoAddress?.let { sessionConnect.pairedHostForSunshine(it) }
        if (pairedHost != null) {
            if (credentialVault.sunshineIdentity(pairedHost) == null) {
                credentialVault.sunshineIdentity(sunshineHostId(videoAddress))?.let {
                    credentialVault.saveSunshineIdentity(pairedHost, pairedHost, it)
                }
            }
            attempts.trackConnectJob(
                connectInternal(
                    pairedHost,
                    companionMode = true,
                    allowFromDisconnected = allowFromDisconnected,
                    automaticOwner = automaticOwner,
                ),
            )
            return@intent
        }
        val attemptOwner = attempts.retire()
        if (state.connection.hostId != hostId) resetPointer()
        if (state.connection.connectionStatus != ConnectionStatus.RECONNECTING) runtime.companionSession = companionMode
        // Video defaults on only for a genuinely new session; a reconnect attempt
        // or retry of the same session keeps the person's explicit choice (RVW-D).
        val sunshineVideoOnConnect = nextSunshineVideoEnabled(
            previousValue = state.video.sunshineVideoEnabled,
            previousHostId = state.connection.hostId,
            nextHostId = hostId,
            previousCompanionMode = state.connection.companionMode,
            nextCompanionMode = runtime.companionSession,
            reconnecting = state.connection.connectionStatus == ConnectionStatus.RECONNECTING,
        )

        val resolvedProfile = launchCredential?.profile ?: profile ?: sessionConnect.resolveProfile(hostId)
        val browserScreenViewOnly = resolvedProfile.pairingAuthority == PairingAuthorityKind.BROWSER_SCREEN
        if (browserScreenViewOnly) runtime.companionSession = false
        companion().invalidateNativeMediaChange()
        val nativeVideoOnConnect = if (state.connection.connectionStatus ==
            ConnectionStatus.RECONNECTING
        ) {
            state.video.nativeVideoEnabled
        } else {
            true
        }
        runtime.lastProfile = resolvedProfile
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
        val companionSession = runtime.companionSession
        reduce {
            state.copy(
                connection = state.connection.copy(
                    hostId = hostId,
                    hostDisplayName = displayName,
                    isVncSession = vncCandidate,
                    isRdpSession = rdpCandidate,
                    macVncTarget = macVncTarget,
                    connectionStatus = ConnectionStatus.CONNECTING,
                    errorMessage = null,
                    pendingVncAuth = null,
                    pendingRdpAuth = null,
                    companionMode = companionSession,
                    browserScreenViewOnly = browserScreenViewOnly,
                    pendingCertTrust = null,
                    sunshineOnly = false,
                    nativeVideoSession = false,
                ),
                input = state.input.copy(
                    pointerMode = pointerMode,
                    watchOnlyMode = browserScreenViewOnly || (state.input.watchOnlyMode && !state.connection.browserScreenViewOnly),
                    permissions = if (browserScreenViewOnly) {
                        SessionPermissions.WatchOnly.copy(canChat = false)
                    } else if (state.connection.browserScreenViewOnly) {
                        SessionPermissions()
                    } else {
                        state.input.permissions
                    },
                    keyboardSheetVisible = if (browserScreenViewOnly) false else state.input.keyboardSheetVisible,
                    literalInputInterruption = null,
                ),
                display = state.display.copy(
                    viewportPreset = ViewportPreset.byId(savedPresetId),
                    smoothScaling = viewerConfig.smoothScaling,
                    displays = if (browserScreenViewOnly) emptyList() else state.display.displays,
                ),
                transfers = state.transfers.copy(
                    vncSftpAvailable = vncCandidate && resolvedProfile.sshTunnel != null,
                    rdpSftpAvailable = rdpCandidate && resolvedProfile.sshTunnel != null,
                    finderVisible = if (browserScreenViewOnly) false else state.transfers.finderVisible,
                ),
                companion = state.companion.copy(
                    notificationContentEnabled = viewerConfig.notificationContentHosts.contains(hostId),
                    companionDeckVisible = companionSession,
                    companionFavorites = viewerConfig.companionFavorites[hostId].orEmpty(),
                    companionDeckLayout = viewerConfig.companionDeckLayout(hostId),
                    companionSnapshot = null,
                    companionTextSubmissions = emptyMap(),
                    companionFeedback = null,
                    companionPreviewLoading = false,
                    companionPreview = null,
                    companionPreviewError = null,
                    companionErrorMessage = null,
                ),
                tools = state.tools.copy(
                    chatVisible = if (browserScreenViewOnly) false else state.tools.chatVisible,
                ),
                video = state.video.copy(
                    sunshineServerInfo = null,
                    sunshineIdentityAvailable = false,
                    sunshinePairing = false,
                    sunshinePairingPin = null,
                    sunshineErrorMessage = null,
                    sunshineSelectedCodec = null,
                    sunshineVideoEnabled = sunshineVideoOnConnect,
                    nativeVideoEnabled = nativeVideoOnConnect,
                    nativeVideoChanging = false,
                    nativeVideoError = null,
                ),
            )
        }
        sunshine().resetAutoStartAttempt()
        pluginCoordinator.ensureBuiltins()

        // A computer may run Sunshine, Lumina, or both. One saved as Sunshine opens straight into
        // it; a typed address is asked first, and a Sunshine answer is remembered by its name.
        val sunshineAddress = sunshineAddressOf(hostId)
            ?: plainSunshineCandidate(hostId).takeIf { profile == null && launchCredential == null && !vncCandidate && !rdpCandidate }
                ?.let { address ->
                    sunshine().probeHost(address).getOrNull()?.let { info ->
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
                    connection = state.connection.copy(
                        connectionStatus = ConnectionStatus.NEGOTIATING,
                        pendingVncAuth = PendingVncAuth(
                            hostId = hostId,
                            displayName = displayName,
                            authMode = resolvedProfile.vncAuthMode,
                            username = resolvedProfile.vncUsername,
                        ),
                    ),
                )
            }
            return@intent
        }
        if (rdpCandidate && rdpPassword.isNullOrBlank()) {
            reduce {
                state.copy(
                    connection = state.connection.copy(
                        connectionStatus = ConnectionStatus.NEGOTIATING,
                        pendingRdpAuth = PendingRdpAuth(
                            hostId = hostId,
                            displayName = displayName,
                            username = resolvedProfile.rdpUsername,
                            domain = resolvedProfile.rdpDomain,
                        ),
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
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
                val message = classifyConnectionError(error)
                val retryReason = SessionLifecyclePolicy.reconnectReason(error, message)
                if (retryReason == null) {
                    if (!attempts.retainTerminalOutcome(attemptOwner, hostId, runtime.engine, message)) return@intent
                    attempts.clearAutomaticChain()
                }
                interactionLogger.state(
                    "screen.session",
                    "connection_status",
                    mapOf("status" to ConnectionStatus.ERROR.name, "error" to message),
                )
                reduce {
                    if (!attempts.owns(attemptOwner, automaticOwner)) {
                        state
                    } else {
                        state.copy(
                            connection = state.connection.copy(
                                connectionStatus = ConnectionStatus.ERROR,
                                errorMessage = message,
                            ),
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
                postSideEffect(SessionSideEffect.ShowToast(message))
                currentCoroutineContext().ensureActive()
                if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
                if (retryReason != null) scheduleAutoReconnect(retryReason)
                return@intent
            }

        reduce {
            state.copy(
                connection = state.connection.copy(
                    connectionPath = negotiated.connectionPath,
                    resolvedEndpoint = negotiated.hostAddress ?: negotiated.relayEndpoint,
                ),
                performance = state.performance.copy(
                    streamQualityLabel = "${qualityProfile.label} · " +
                        "${negotiated.agreed.maxResolution.width}×${negotiated.agreed.maxResolution.height}",
                ),
            )
        }

        // Browser authority was validated by ConnectToHostUseCase against the
        // confirmed view-only grant and endpoint key. Native hosts still need DER.
        if (negotiated.agreed.e2ee &&
            negotiated.agreed.transport != TransportType.VNC &&
            negotiated.pairingAuthority != PairingAuthorityKind.BROWSER_SCREEN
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
                    accessAsk.accessAddress = negotiated.hostAddress
                    val message = NOT_PAIRED_MESSAGE
                    reduce {
                        state.copy(
                            connection = state.connection.copy(
                                connectionStatus = ConnectionStatus.ERROR,
                                errorMessage = message,
                            ),
                        )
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
                        state.copy(
                            connection = state.connection.copy(
                                connectionStatus = ConnectionStatus.ERROR,
                                errorMessage = message,
                            ),
                        )
                    }
                    postSideEffect(SessionSideEffect.ShowToast(message))
                    return@intent
                }
                CertTrustDecision.NEEDS_PROMPT -> {
                    pendingNegotiated = negotiated
                    reduce {
                        state.copy(
                            connection = state.connection.copy(
                                connectionStatus = ConnectionStatus.NEGOTIATING,
                                pendingCertTrust = PendingCertTrust(
                                    hostId = hostId,
                                    displayName = state.connection.hostDisplayName,
                                    fingerprint = fingerprint,
                                ),
                            ),
                        )
                    }
                    return@intent
                }
                CertTrustDecision.TRUSTED -> Unit
            }
        }

        pendingVncNegotiated = negotiated
        currentCoroutineContext().ensureActive()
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

    fun submitVncPassword(password: String, username: String?) = host.intent {
        val pending = state.connection.pendingVncAuth ?: return@intent
        val profile = runtime.lastProfile ?: sessionConnect.resolveProfile(pending.hostId)
        val config = configRepository.getConfig()
        val streaming = config.streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        reduce {
            state.copy(
                connection = state.connection.copy(
                    pendingVncAuth = null,
                    connectionStatus = ConnectionStatus.CONNECTING,
                    errorMessage = null,
                ),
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
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = classifyConnectionError(error)
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            errorMessage = message,
                            pendingVncAuth = pending,
                        ),
                    )
                }
                postSideEffect(SessionSideEffect.ShowToast(message))
                return@intent
            }
        pendingVncNegotiated = negotiated
        currentCoroutineContext().ensureActive()
        openProtocolConnection(
            hostId = pending.hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
        )
    }

    fun dismissVncAuth() = host.intent {
        reduce {
            state.copy(
                connection = state.connection.copy(
                    pendingVncAuth = null,
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    errorMessage = "Connection cancelled — credentials were not provided.",
                ),
            )
        }
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

    fun submitRdpPassword(password: String, username: String, domain: String?) = host.intent {
        val pending = state.connection.pendingRdpAuth ?: return@intent
        val profile = runtime.lastProfile ?: sessionConnect.resolveProfile(pending.hostId)
        val config = configRepository.getConfig()
        val streaming = config.streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        reduce {
            state.copy(
                connection = state.connection.copy(
                    pendingRdpAuth = null,
                    connectionStatus = ConnectionStatus.CONNECTING,
                    errorMessage = null,
                ),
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
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val message = classifyConnectionError(error)
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            errorMessage = message,
                            pendingRdpAuth = pending,
                        ),
                    )
                }
                postSideEffect(SessionSideEffect.ShowToast(message))
                return@intent
            }
        runtime.scope.launch {
            runCatching {
                credentialVault.saveRdpPassword(pending.hostId, pending.displayName, password)
            }.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(error.message ?: "Couldn’t save the RDP password on this device."),
                )
            }
        }
        currentCoroutineContext().ensureActive()
        openProtocolConnection(
            hostId = pending.hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
        )
    }

    fun dismissRdpAuth() = host.intent {
        reduce {
            state.copy(
                connection = state.connection.copy(
                    pendingRdpAuth = null,
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    errorMessage = "Connection cancelled — credentials were not provided.",
                ),
            )
        }
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

    fun confirmCertTrust() = host.intent {
        val pending = state.connection.pendingCertTrust ?: return@intent
        val negotiated = pendingNegotiated ?: return@intent
        val profile = runtime.lastProfile ?: return@intent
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
        reduce {
            state.copy(
                connection = state.connection.copy(
                    pendingCertTrust = null,
                ),
            )
        }
        val streaming = configRepository.getConfig().streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        currentCoroutineContext().ensureActive()
        openProtocolConnection(
            hostId = pending.hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
        )
    }

    fun rejectCertTrust() = host.intent {
        pendingNegotiated = null
        reduce {
            state.copy(
                connection = state.connection.copy(
                    pendingCertTrust = null,
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    errorMessage = "Connection cancelled — host certificate was not trusted.",
                ),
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
        automaticOwner: SessionConnectionAttempts.AutomaticReconnectOwner? = null,
        attemptOwner: SessionConnectionAttempts.ConnectionAttemptOwner = attempts.owner,
    ) = attempts.trackConnectJob(
        host.intent {
            if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
            adaptiveQuality.stop()
            val relayEndpoint = negotiated.relayEndpoint
            if (relayEndpoint != null) {
                connectivity.connectViaRelay(profile.hostId, relayEndpoint)
            } else {
                connectivity.connectP2P(profile.hostId)
            }

            currentCoroutineContext().ensureActive()
            if (!attempts.automaticConnectAllowed(automaticOwner)) return@intent
            val protocolEngine =
                engineFactory.create(
                    transport = negotiated.agreed.transport,
                    capabilities = negotiated.agreed,
                )
            // Some protocol factories reuse their engine. Its old disconnect
            // must finish before connect can publish a new live session.
            runtime.retiringEngine?.takeIf { it.first === protocolEngine }?.second?.join()
            currentCoroutineContext().ensureActive()
            runtime.engine = protocolEngine
            protocolEngine.setAppForeground(!runtime.sessionBackgrounded)
            currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    runtime.teardownScope.launch { runCatching { runtime.disposeProtocolEngine(protocolEngine) } }
                }
            }
            // Transmission-boundary consent (N06): the host itself omits
            // notification content unless this computer's session opted in.
            protocolEngine.setNotificationContentSubscription(state.companion.notificationContentEnabled)

            val companionSession = runtime.companionSession
            val vncSession = negotiated.agreed.transport == TransportType.VNC
            val rdpSession = negotiated.agreed.transport == TransportType.RDP
            val protocolBridgeSession = vncSession || rdpSession
            reduce {
                state.copy(
                    connection = state.connection.copy(
                        isVncSession = vncSession,
                        isRdpSession = rdpSession,
                        nativeVideoSession = !companionSession && negotiated.agreed.transport == TransportType.QUIC,
                    ),
                    transfers = state.transfers.copy(
                        vncSftpAvailable = vncSession && negotiated.sshTunnel != null,
                        rdpSftpAvailable = rdpSession && negotiated.sshTunnel != null,
                    ),
                    companion = state.companion.copy(
                        companionDeckVisible = companionSession || (!companionSession && negotiated.agreed.transport == TransportType.QUIC),
                    ),
                )
            }
            if (!attempts.automaticConnectAllowed(automaticOwner)) {
                runtime.teardownScope.launch { runCatching { runtime.disposeProtocolEngine(protocolEngine) } }
                return@intent
            }
            val connectResult =
                if (runtime.companionSession) {
                    protocolEngine.connectDesktopCompanion(negotiated)
                } else {
                    protocolEngine.connect(negotiated)
                }
            currentCoroutineContext().ensureActive()
            fun ownsConnectionAttempt() = attempts.owns(attemptOwner, automaticOwner) && runtime.engine === protocolEngine
            if (!ownsConnectionAttempt()) return@intent
            val readyResult = if (connectResult.isSuccess) {
                // Retained native closure feedback must be observed before optional
                // post-connect control operations can fail on a just-closed peer.
                engineObserver().observeConnectionEvents(protocolEngine)
                if (state.connection.nativeVideoSession && !state.video.nativeVideoEnabled) {
                    try {
                        protocolEngine.setDesktopVideoEnabled(false)
                    } catch (cancelled: CancellationException) {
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
            currentCoroutineContext().ensureActive()
            if (!ownsConnectionAttempt()) return@intent
            readyResult
                .onSuccess {
                    currentCoroutineContext().ensureActive()
                    // The configuration sender captures the authenticated engine
                    // generation, so bind it only after connect has established it.
                    val adaptiveActive = adaptiveQuality.setup(
                        protocolEngine = protocolEngine,
                        ceiling = negotiated.agreed,
                        adaptiveEnabled = streaming.adaptiveQuality && !protocolBridgeSession,
                        lockFrameRate = streaming.frameRateLock,
                    )
                    reduce {
                        state.copy(
                            performance = state.performance.copy(
                                adaptiveQualityActive = adaptiveActive,
                            ),
                        )
                    }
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
                        runtime.scope.launch {
                            runCatching {
                                credentialVault.saveVncPassword(
                                    hostId = hostId,
                                    displayName = state.connection.hostDisplayName,
                                    password = savedPassword,
                                )
                            }.onFailure { error ->
                                currentCoroutineContext().ensureActive()
                                if (error is CancellationException) throw error
                                postSideEffect(
                                    SessionSideEffect.ShowToast(
                                        error.message ?: "Couldn’t save the VNC password on this device.",
                                    ),
                                )
                            }
                        }
                    }
                    val bridgeRecording = protocolBridgeSession && isSessionRecordingExportSupported()
                    if (runtime.engine !== protocolEngine || !protocolEngine.isConnected) return@onSuccess
                    attempts.autoReconnectAttempts = 0
                    attempts.clearAutomaticChain()
                    reduce {
                        state.copy(
                            connection = state.connection.copy(
                                connectionStatus = ConnectionStatus.CONNECTED,
                                resolvedEndpoint = connectedEndpoint ?: state.connection.resolvedEndpoint,
                                connectionPath = if (connectedEndpoint != null && negotiated.agreed.transport == TransportType.QUIC) {
                                    com.lumina.connectivity.util.authenticatedEndpointPath(connectedEndpoint, negotiated.connectionPath)
                                } else {
                                    state.connection.connectionPath
                                },
                            ),
                            input = state.input.copy(
                                // Native direction belongs to the fresh host connection, whose default is normal.
                                reverseScroll = if (protocolEngine.scrollDirectionHandledByHost) false else state.input.reverseScroll,
                            ),
                            media = state.media.copy(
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
                            ),
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    // The computer's sound plays here from the start, like every other remote
                    // desktop app; the toolbar's speaker turns it off, Settings for good.
                    val computerSound = runCatching { configRepository.getConfig().features.sessionAudio }.getOrDefault(true)
                    if (computerSound &&
                        state.media.audioSupported &&
                        !runtime.companionSession &&
                        !state.connection.browserScreenViewOnly
                    ) {
                        features().toggleAudio()
                    }
                    // Arm the health clocks from stream start: a wanted
                    // video path that produces neither a frame nor an
                    // idle-healthy statement past the Starting grace is
                    // itself an interruption.
                    videoHealth.reset(armNow = true)
                    if (state.video.sunshineVideoEnabled && runtime.companionSession) sunshine().startStream(autoStart = true)
                    // The semantic deck is useful alongside video as well as in
                    // control-only mode; fetch its snapshot whenever the session
                    // transport exposes the companion API.
                    if (!state.connection.browserScreenViewOnly) {
                        companion().refreshDesktopCompanion()
                        if (state.transfers.finderVisible) finder().refreshRemoteFinder()
                    }
                    pluginCoordinator.onSessionConnected(negotiated.sessionId)
                    if (!runtime.companionSession) {
                        engineObserver().observe(
                            protocolEngine = protocolEngine,
                            currentViewportPreset = { state.display.viewportPreset },
                        )
                    } else {
                        // Companion sessions still need lifecycle events (Reconnecting,
                        // UnrecoverableError); media/clipboard flows stay unsubscribed.
                        engineObserver().observeConnectionEvents(protocolEngine)
                    }
                }.onFailure { error ->
                    currentCoroutineContext().ensureActive()
                    if (error is CancellationException) throw error
                    if (!ownsConnectionAttempt()) return@intent
                    if (vncSession && isVncAuthFailure(error)) {
                        reduce {
                            state.copy(
                                connection = state.connection.copy(
                                    connectionStatus = ConnectionStatus.NEGOTIATING,
                                    errorMessage = null,
                                    pendingVncAuth = PendingVncAuth(
                                        hostId = hostId,
                                        displayName = state.connection.hostDisplayName,
                                        authMode = profile.vncAuthMode,
                                        username = profile.vncUsername,
                                    ),
                                ),
                            )
                        }
                        pendingVncNegotiated = negotiated
                        return@intent
                    }
                    val message = classifyConnectionError(error, negotiated.agreed.transport)
                    val retryReason = SessionLifecyclePolicy.reconnectReason(error, message)
                    if (retryReason == null) {
                        if (!attempts.retainTerminalOutcome(attemptOwner, hostId, protocolEngine, message)) return@intent
                        attempts.clearAutomaticChain()
                    }
                    if (connectResult.isSuccess) {
                        // A failed restoration has already opened an authenticated
                        // connection. Retire that captured owner before publishing
                        // failure or retrying; a replaced attempt cannot stop its observer.
                        engineObserver().stopObserving()
                        runtime.teardownScope.launch { runCatching { runtime.disposeProtocolEngine(protocolEngine) } }.join()
                        currentCoroutineContext().ensureActive()
                        if (!ownsConnectionAttempt()) return@intent
                    }
                    interactionLogger.state(
                        "screen.session",
                        "connection_status",
                        mapOf("status" to ConnectionStatus.ERROR.name, "error" to message),
                    )
                    reduce {
                        if (!ownsConnectionAttempt()) {
                            state
                        } else {
                            state.copy(
                                connection = state.connection.copy(
                                    connectionStatus = ConnectionStatus.ERROR,
                                    errorMessage = message,
                                ),
                            )
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!ownsConnectionAttempt()) return@intent
                    postSideEffect(SessionSideEffect.ShowToast(message))
                    currentCoroutineContext().ensureActive()
                    if (!ownsConnectionAttempt()) return@intent
                    if (retryReason != null) scheduleAutoReconnect(retryReason)
                }
            pendingNegotiated = null
            pendingVncNegotiated = null
        },
    )

    /** Opens the deck on a Sunshine-only computer: its stream, pairing and input, without desktop controls. */
    private suspend fun SessionSyntax.startSunshineOnly(address: String, knownName: String?) {
        runtime.companionSession = true
        val name = knownName ?: sunshine().probeHost(address).getOrNull()?.name?.takeIf { it.isNotBlank() } ?: address
        val sunshineHostIdValue = sunshineHostId(address)
        val savedSunshineIdentity = credentialVault.sunshineIdentity(sunshineHostIdValue) != null
        val contentConsent = configRepository.getConfig().viewer.notificationContentHosts.contains(sunshineHostIdValue)
        reduce {
            state.copy(
                connection = state.connection.copy(
                    hostId = sunshineHostIdValue,
                    hostDisplayName = name,
                    companionMode = true,
                    sunshineOnly = true,
                    resolvedEndpoint = address,
                    connectionPath = null,
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
                companion = state.companion.copy(
                    companionDeckVisible = true,
                    companionLoading = false,
                    companionSnapshot = DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = true),
                    notificationContentEnabled = contentConsent,
                ),
                video = state.video.copy(
                    sunshineIdentityAvailable = savedSunshineIdentity,
                ),
            )
        }
        if (state.video.sunshineVideoEnabled) sunshine().startStream(autoStart = true)
    }

    private fun isVncAuthFailure(error: Throwable): Boolean {
        // Only positively auth-classified failures re-prompt for credentials.
        // Bare transport classifications (FfiException "ConnectionFailed", a
        // plain "connection failed") stay transient and go to auto-reconnect.
        return RustBridgeErrorMapping.classify(error) is ConnectionFailureKind.Auth
    }
}
