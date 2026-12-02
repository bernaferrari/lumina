package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.rdp.isRdpSession
import com.lumina.connectivity.vnc.isVncSession
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamQualityProfile
import com.lumina.domain.model.StreamingSettings
import com.lumina.domain.model.TransportType
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.protocol.ProtocolEngineFactory
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.eventlog.InteractionLogger
import com.lumina.plugins.SessionPluginCoordinator
import com.lumina.ui.platform.isSessionRecordingExportSupported
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_save_the_rdp_password
import com.lumina.ui.res.msg_couldn_t_save_the_vnc_password
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.PendingVncAuth
import com.lumina.ui.viewmodel.SessionEngineObserver
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.classifyConnectionError
import com.lumina.ui.viewmodel.connectionErrorText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/**
 * Brings up the protocol engine for a negotiated session and publishes the
 * connected state, or the failure (re-prompting VNC credentials, retaining a
 * terminal outcome, or handing a transient one to auto-reconnect). Every step
 * re-checks that its attempt still owns the session.
 */
internal class SessionProtocolOpener(
    private val host: SessionHost,
    private val runtime: SessionRuntime,
    private val attempts: SessionConnectionAttempts,
    private val connectivity: ConnectivityManager,
    private val engineFactory: ProtocolEngineFactory,
    private val pluginCoordinator: SessionPluginCoordinator,
    private val configRepository: ConfigRepository,
    private val sessionConnect: SessionConnectCoordinator,
    private val interactionLogger: InteractionLogger,
    private val credentialVault: CredentialVault,
    private val engineObserver: () -> SessionEngineObserver,
    private val adaptiveQuality: SessionAdaptiveQuality,
    private val videoHealth: SessionVideoHealthWatch,
    private val sunshine: () -> SunshineSessionOrchestrator,
    private val companion: () -> SessionCompanionController,
    private val features: () -> SessionFeatureController,
    private val finder: () -> SessionFinderController,
    private val scheduleAutoReconnect: (String) -> Unit,
) {
    /** The negotiated session waiting on the person's certificate decision. */
    var pendingNegotiated: NegotiatedSession? = null

    fun open(
        hostId: String,
        profile: ConnectionProfile,
        negotiated: NegotiatedSession,
        streaming: StreamingSettings,
        qualityProfile: StreamQualityProfile,
        automaticOwner: SessionConnectionAttempts.AutomaticReconnectOwner? = null,
        attemptOwner: SessionConnectionAttempts.ConnectionAttemptOwner,
    ): Job = attempts.trackConnectJob(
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
            if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
            val protocolEngine =
                engineFactory.create(
                    transport = negotiated.agreed.transport,
                    capabilities = negotiated.agreed,
                )
            // Some protocol factories reuse their engine. Its old disconnect
            // must finish before connect can publish a new live session.
            val lease = runtime.claimEngine(protocolEngine) { attempts.owns(attemptOwner, automaticOwner) }
                ?: return@intent
            protocolEngine.setAppForeground(!runtime.sessionBackgrounded)
            currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    runtime.retireEngine(lease)
                }
            }
            // Transmission-boundary consent (N06): the host itself omits
            // notification content unless this computer's session opted in.
            protocolEngine.setNotificationContentSubscription(state.companion.notificationContentEnabled)

            val companionSession = runtime.companionSession
            val vncSession = negotiated.agreed.transport == TransportType.VNC
            val rdpSession = negotiated.agreed.transport == TransportType.RDP
            val protocolBridgeSession = vncSession || rdpSession || negotiated.agreed.transport == TransportType.GLIFF
            reduce {
                state.copy(
                    connection = state.connection.copy(
                        isVncSession = vncSession,
                        isRdpSession = rdpSession,
                        isGliffSession = negotiated.agreed.transport == TransportType.GLIFF,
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
            if (!attempts.owns(attemptOwner, automaticOwner) || !runtime.ownsEngine(lease)) {
                runtime.retireEngine(lease)
                return@intent
            }
            val connectResult =
                if (runtime.companionSession) {
                    protocolEngine.connectDesktopCompanion(negotiated)
                } else {
                    protocolEngine.connect(negotiated)
                }
            currentCoroutineContext().ensureActive()
            var retired = false
            fun ownsConnectionAttempt() = attempts.owns(attemptOwner, automaticOwner) &&
                (runtime.ownsEngine(lease) || (retired && runtime.engineLease == null))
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
                    // Recent-computer history is optional persistence. A storage
                    // failure must not strand an authenticated engine before its
                    // connected state and frame observer have been published.
                    try {
                        if (!ownsConnectionAttempt()) return@onSuccess
                        sessionConnect.recordSuccessfulConnection(hostId, state.connection.hostDisplayName)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // The live session remains usable even if history is unavailable.
                    }
                    currentCoroutineContext().ensureActive()
                    if (!ownsConnectionAttempt()) return@onSuccess
                    val vncCredential = negotiated.vncPassword != null
                    (negotiated.vncPassword ?: negotiated.rdpPassword)?.let { savedPassword ->
                        runtime.scope.launch {
                            suspendRunCatching {
                                val authenticatedProfile = if (vncCredential) {
                                    profile.copy(vncUsername = negotiated.vncUsername ?: profile.vncUsername)
                                } else {
                                    profile.copy(
                                        rdpUsername = negotiated.rdpUsername ?: profile.rdpUsername,
                                        rdpDomain = negotiated.rdpDomain ?: profile.rdpDomain,
                                    )
                                }
                                credentialVault.saveNativePassword(authenticatedProfile, savedPassword, vnc = vncCredential)
                            }.onFailure { error ->
                                currentCoroutineContext().ensureActive()
                                val fallback = if (vncCredential) {
                                    Res.string.msg_couldn_t_save_the_vnc_password
                                } else {
                                    Res.string.msg_couldn_t_save_the_rdp_password
                                }
                                postSideEffect(
                                    SessionSideEffect.ShowToast(
                                        error.message?.let(::verbatim) ?: uiText(fallback),
                                    ),
                                )
                            }
                        }
                    }
                    val bridgeRecording = (vncSession || rdpSession) && isSessionRecordingExportSupported()
                    if (runtime.engine !== protocolEngine || !protocolEngine.isConnected) return@onSuccess
                    attempts.autoReconnectAttempts = 0
                    attempts.clearAutomaticChain()
                    reduce {
                        state.copy(
                            connection = state.connection.copy(
                                connectionStatus = ConnectionStatus.CONNECTED,
                                errorMessage = null,
                                resolvedEndpoint = connectedEndpoint ?: state.connection.resolvedEndpoint,
                                connectionPath = if (connectedEndpoint != null && negotiated.agreed.transport == TransportType.QUIC) {
                                    com.lumina.connectivity.util.authenticatedEndpointPath(connectedEndpoint, negotiated.connectionPath)
                                } else {
                                    state.connection.connectionPath
                                },
                            ),
                            video = state.video.copy(cursorPresentation = protocolEngine.cursorPresentation),
                            input = state.input.copy(
                                // Native direction belongs to the fresh host connection, whose default is normal.
                                reverseScroll = if (protocolEngine.scrollDirectionHandledByHost) false else state.input.reverseScroll,
                            ),
                            media = state.media.copy(
                                collaborationSupported = negotiated.agreed.collaboration && !protocolBridgeSession,
                                collaborationEnabled = false,
                                audioSupported = negotiated.agreed.bidirectionalAudio && !protocolBridgeSession,
                                audioEnabled = false,
                                recordingSupported = if (protocolBridgeSession) {
                                    bridgeRecording
                                } else {
                                    negotiated.agreed.recording
                                },
                                partialRecording = bridgeRecording,
                                recordingEnabled = false,
                            ),
                        )
                    }
                    currentCoroutineContext().ensureActive()
                    // The computer's sound plays here from the start, like every other remote
                    // desktop app; the toolbar's speaker turns it off, Settings for good.
                    val computerSound = suspendRunCatching { configRepository.getConfig().features.sessionAudio }.getOrDefault(true)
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
                        if (state.connection.supportsCompanionDeck) companion().refreshDesktopCompanion()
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
                    if (rdpSession && isCredentialRejection(error)) {
                        if (!attempts.offerPrompt(attemptOwner, SessionConnectionAttempts.Prompt.RDP)) return@intent
                        reduce {
                            if (!attempts.owns(attemptOwner, automaticOwner)) return@reduce state
                            state.copy(
                                connection = state.connection.copy(
                                    connectionStatus = ConnectionStatus.NEGOTIATING,
                                    errorMessage = null,
                                    pendingRdpAuth = com.lumina.ui.viewmodel.PendingRdpAuth(
                                        hostId,
                                        state.connection.hostDisplayName,
                                        negotiated.rdpUsername,
                                        negotiated.rdpDomain,
                                        rejected = true,
                                    ),
                                ),
                            )
                        }
                        return@intent
                    }
                    if (vncSession && isCredentialRejection(error)) {
                        if (!attempts.offerPrompt(attemptOwner, SessionConnectionAttempts.Prompt.VNC)) return@intent
                        reduce {
                            if (!attempts.owns(attemptOwner, automaticOwner)) return@reduce state
                            state.copy(
                                connection = state.connection.copy(
                                    connectionStatus = ConnectionStatus.NEGOTIATING,
                                    errorMessage = null,
                                    pendingVncAuth = PendingVncAuth(
                                        hostId = hostId,
                                        displayName = state.connection.hostDisplayName,
                                        authMode = profile.vncAuthMode,
                                        username = profile.vncUsername,
                                        rejected = true,
                                    ),
                                ),
                            )
                        }
                        return@intent
                    }
                    var failure = error
                    if (connectResult.isFailure) {
                        val config = configRepository.getConfig()
                        currentCoroutineContext().ensureActive()
                        if (!ownsConnectionAttempt()) return@intent
                        val relayProfile = relayFallbackProfile(profile, config, negotiated, error, state.video.nativeVideoEnabled)
                        if (relayProfile != null) {
                            // No parallel owner: retire the failed QUIC engine before
                            // asking the relay for a separately authenticated session.
                            retired = true
                            runtime.retireEngine(lease)?.join()
                            currentCoroutineContext().ensureActive()
                            if (!ownsConnectionAttempt()) return@intent
                            runtime.lastProfile = relayProfile
                            runtime.companionSession = false
                            val relay = try {
                                Result.success(
                                    sessionConnect.negotiateConnect(relayProfile, config).also { candidate ->
                                        require(
                                            candidate.agreed.transport == TransportType.WEBRTC &&
                                                candidate.hostCertB64 == negotiated.hostCertB64 &&
                                                candidate.e2eeCredential == negotiated.e2eeCredential,
                                        ) { "The computer's pairing changed. Reconnect to verify it." }
                                    },
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (relayError: Exception) {
                                Result.failure(relayError)
                            }
                            currentCoroutineContext().ensureActive()
                            if (!ownsConnectionAttempt()) return@intent
                            val relaySession = relay.getOrNull()
                            if (relaySession != null) {
                                // WebRTC provides the desktop stream; companion-only
                                // controls require QUIC. Never enable video when the
                                // person explicitly turned it off (policy above).
                                reduce {
                                    state.copy(
                                        connection = state.connection.copy(
                                            companionMode = false,
                                            connectionPath = relaySession.connectionPath,
                                            resolvedEndpoint = relaySession.relayEndpoint,
                                        ),
                                    )
                                }
                                pendingNegotiated = null
                                open(hostId, relayProfile, relaySession, streaming, qualityProfile, automaticOwner, attemptOwner)
                                return@intent
                            }
                            failure = requireNotNull(relay.exceptionOrNull())
                        }
                    }
                    val message = classifyConnectionError(failure, negotiated.agreed.transport)
                    val retryReason = SessionLifecyclePolicy.reconnectReason(failure, message)
                    if (connectResult.isSuccess) {
                        // A failed restoration has already opened an authenticated
                        // connection. Retire that captured owner before publishing
                        // failure or retrying; a replaced attempt cannot stop its observer.
                        engineObserver().stopObserving()
                        retired = true
                        runtime.retireEngine(lease)?.join()
                        currentCoroutineContext().ensureActive()
                        if (!ownsConnectionAttempt()) return@intent
                    }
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
                        if (!ownsConnectionAttempt()) {
                            state
                        } else {
                            state.copy(
                                connection = state.connection.copy(
                                    connectionStatus = ConnectionStatus.ERROR,
                                    errorMessage = connectionErrorText(message),
                                ),
                            )
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    if (!ownsConnectionAttempt()) return@intent
                    postSideEffect(SessionSideEffect.ShowToast(connectionErrorText(message)))
                    currentCoroutineContext().ensureActive()
                    if (!ownsConnectionAttempt()) return@intent
                    if (retryReason != null) scheduleAutoReconnect(retryReason)
                }
            pendingNegotiated = null
        },
    )

    private fun isCredentialRejection(error: Throwable): Boolean {
        // Only positively auth-classified failures re-prompt for credentials.
        // Bare transport classifications (FfiException "ConnectionFailed", a
        // plain "connection failed") stay transient and go to auto-reconnect.
        return RustBridgeErrorMapping.classify(error) is ConnectionFailureKind.Auth
    }
}
