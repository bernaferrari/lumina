package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.rdp.isRdpSession
import com.lumina.connectivity.vnc.isMacOsVncTarget
import com.lumina.connectivity.vnc.isVncSession
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.PairingAuthorityKind
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.StreamQualityProfiles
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
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_connection_cancelled_credentials_were_not_provid
import com.lumina.ui.res.msg_connection_cancelled_host_certificate_was_not
import com.lumina.ui.res.msg_could_not_stage_paired_host_certificate
import com.lumina.ui.res.msg_quality_fixed_level
import com.lumina.ui.res.msg_retry_connection_in_progress
import com.lumina.ui.res.msg_this_computer_needs_a_paired_host
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.ConnectionErrorMessages
import com.lumina.ui.viewmodel.NOT_PAIRED_MESSAGE
import com.lumina.ui.viewmodel.PendingCertTrust
import com.lumina.ui.viewmodel.PendingRdpAuth
import com.lumina.ui.viewmodel.PendingVncAuth
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.classifyConnectionError
import com.lumina.ui.viewmodel.connectionErrorText
import com.lumina.ui.viewmodel.nextSunshineVideoEnabled
import com.lumina.ui.viewmodel.plainSunshineCandidate
import com.lumina.ui.viewmodel.qualityProfileLabel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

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
    private val configRepository: ConfigRepository,
    private val interactionLogger: InteractionLogger,
    private val rustBridge: RustEngineBridge,
    private val credentialVault: CredentialVault,
    private val sunshine: () -> SunshineSessionOrchestrator,
    private val companion: () -> SessionCompanionController,
    private val accessAsk: SessionAccessAsk,
    private val resetPointer: () -> Unit,
    private val scheduleAutoReconnect: (String) -> Unit,
    private val opener: SessionProtocolOpener,
) {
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
        admission: SessionConnectionAttempts.ConnectionAttemptOwner = attempts.owner,
    ): Job = host.intent {
        if (!attempts.owns(admission, automaticOwner)) return@intent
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
        val attemptOwner = attempts.begin(admission) ?: return@intent
        automaticOwner?.let { attempts.autoReconnectAttempts = it.attempt + 1 }
        val videoAddress = sunshineAddressOf(hostId)
            ?: plainSunshineCandidate(hostId).takeIf { profile == null && launchCredential == null }
        val pairedHost = videoAddress?.let { sessionConnect.pairedHostForSunshine(it) }
        if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
        if (pairedHost != null) {
            if (credentialVault.sunshineIdentity(pairedHost) == null) {
                credentialVault.sunshineIdentity(sunshineHostId(videoAddress))?.let {
                    credentialVault.saveSunshineIdentity(pairedHost, pairedHost, it)
                }
            }
            if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
            attempts.trackConnectJob(
                connectInternal(
                    pairedHost,
                    companionMode = true,
                    allowFromDisconnected = allowFromDisconnected,
                    automaticOwner = automaticOwner,
                    admission = attemptOwner,
                ),
            )
            return@intent
        }
        val hostChanged = state.connection.hostId != hostId
        if (hostChanged) resetPointer()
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
        if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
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
        if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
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
        val gliffTransport = resolvedProfile.preferredTransport == TransportType.GLIFF
        val companionSession = runtime.companionSession
        reduce {
            state.copy(
                connection = state.connection.copy(
                    hostId = hostId,
                    hostDisplayName = displayName,
                    isVncSession = vncCandidate,
                    isRdpSession = rdpCandidate,
                    isGliffSession = gliffTransport,
                    macVncTarget = macVncTarget,
                    connectionStatus = ConnectionStatus.CONNECTING,
                    errorMessage = automaticOwner?.let {
                        uiText(
                            Res.string.msg_retry_connection_in_progress,
                            it.attempt + 1,
                            SessionLifecyclePolicy.MAX_AUTO_RECONNECT_ATTEMPTS,
                        )
                    },
                    accessAsk = null,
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
                    displays = if (browserScreenViewOnly || hostChanged) emptyList() else state.display.displays,
                    selectedDisplayIndex = if (browserScreenViewOnly || hostChanged) 0 else state.display.selectedDisplayIndex,
                    selectedDisplayName = if (browserScreenViewOnly || hostChanged) null else state.display.selectedDisplayName,
                    displayPickerVisible = if (hostChanged) false else state.display.displayPickerVisible,
                ),
                transfers = state.transfers.copy(
                    vncSftpAvailable = vncCandidate && resolvedProfile.sshTunnel != null,
                    rdpSftpAvailable = rdpCandidate && resolvedProfile.sshTunnel != null,
                    finderVisible = if (browserScreenViewOnly || gliffTransport) false else state.transfers.finderVisible,
                    finderLoading = if (gliffTransport) false else state.transfers.finderLoading,
                    finderListing = if (gliffTransport) null else state.transfers.finderListing,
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
                    cursorPresentation = com.lumina.engine.protocol.CursorPresentation.Unspecified,
                    nativeVideoChanging = false,
                    nativeVideoError = null,
                ),
            )
        }
        sunshine().resetAutoStartAttempt()

        // A computer may run Sunshine, Lumina, or both. One saved as Sunshine opens straight into
        // it; a typed address is asked first, and a Sunshine answer is remembered by its name.
        val sunshineAddress = sunshineAddressOf(hostId)
            ?: plainSunshineCandidate(hostId).takeIf {
                profile == null &&
                    launchCredential == null &&
                    !vncCandidate &&
                    !rdpCandidate &&
                    resolvedProfile.preferredTransport != TransportType.GLIFF
            }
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
        val vncPassword = if (vncCandidate) launchCredential?.password ?: sessionConnect.vncPassword(resolvedProfile) else null
        val rdpPassword = if (rdpCandidate) launchCredential?.password ?: sessionConnect.rdpPassword(resolvedProfile) else null
        if (vncCandidate && vncPassword.isNullOrBlank() && resolvedProfile.vncAuthMode != VncAuthMode.NONE) {
            if (!attempts.offerPrompt(attemptOwner, SessionConnectionAttempts.Prompt.VNC)) return@intent
            reduce {
                if (!attempts.owns(attemptOwner, automaticOwner)) return@reduce state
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
            if (!attempts.offerPrompt(attemptOwner, SessionConnectionAttempts.Prompt.RDP)) return@intent
            reduce {
                if (!attempts.owns(attemptOwner, automaticOwner)) return@reduce state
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
                val message = classifyConnectionError(error, vnc = vncCandidate, mac = macVncTarget)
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
                                errorMessage = connectionErrorText(message),
                            ),
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                if (!attempts.owns(attemptOwner, automaticOwner)) return@intent
                postSideEffect(SessionSideEffect.ShowToast(connectionErrorText(message)))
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
                    streamQualityLabel = uiText(
                        Res.string.msg_quality_fixed_level,
                        qualityProfileLabel(qualityProfile),
                        negotiated.agreed.maxResolution.width,
                        negotiated.agreed.maxResolution.height,
                    ),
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
                suspendRunCatching {
                    val certPath = negotiated.hostCertB64?.let {
                        requireNotNull(stageRelayHostCert(it)) { uiText(Res.string.msg_could_not_stage_paired_host_certificate) }
                    }?.let(::resolveHostCertPath)
                        ?: requireNotNull(negotiated.certPath) { uiText(Res.string.msg_this_computer_needs_a_paired_host) }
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
                                errorMessage = connectionErrorText(message),
                            ),
                        )
                    }
                    postSideEffect(SessionSideEffect.ShowToast(connectionErrorText(message)))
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
                    val message = ConnectionErrorMessages.FINGERPRINT_MISMATCH
                    reduce {
                        state.copy(
                            connection = state.connection.copy(
                                connectionStatus = ConnectionStatus.ERROR,
                                errorMessage = connectionErrorText(message),
                            ),
                        )
                    }
                    postSideEffect(SessionSideEffect.ShowToast(connectionErrorText(message)))
                    return@intent
                }
                CertTrustDecision.NEEDS_PROMPT -> {
                    if (!attempts.offerPrompt(attemptOwner, SessionConnectionAttempts.Prompt.CERTIFICATE)) return@intent
                    opener.pendingNegotiated = negotiated
                    reduce {
                        if (!attempts.owns(attemptOwner, automaticOwner)) return@reduce state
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

        currentCoroutineContext().ensureActive()
        opener.open(
            hostId = hostId,
            profile = resolvedProfile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
            automaticOwner = automaticOwner,
            attemptOwner = attemptOwner,
        )
    }

    private fun answerPrompt(
        prompt: SessionConnectionAttempts.Prompt,
        answer: suspend SessionSyntax.(SessionConnectionAttempts.ConnectionAttemptOwner) -> Unit,
    ): Job {
        val owner = attempts.claimPrompt(prompt) ?: return Job().apply { complete() }
        return attempts.trackConnectJob(
            host.intent {
                if (attempts.owns(owner, null)) answer(owner)
            },
        )
    }

    fun submitVncPassword(password: String, username: String?) = answerPrompt(SessionConnectionAttempts.Prompt.VNC) { owner ->
        val pending = state.connection.pendingVncAuth ?: return@answerPrompt
        val profile = runtime.lastProfile ?: sessionConnect.resolveProfile(pending.hostId)
        val config = configRepository.getConfig()
        val streaming = config.streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        reduce {
            if (!attempts.owns(owner, null)) return@reduce state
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
                if (!attempts.offerPrompt(owner, SessionConnectionAttempts.Prompt.VNC)) return@answerPrompt
                reduce {
                    if (!attempts.owns(owner, null)) return@reduce state
                    state.copy(
                        connection = state.connection.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            errorMessage = connectionErrorText(message),
                            pendingVncAuth = pending,
                        ),
                    )
                }
                if (!attempts.owns(owner, null)) return@answerPrompt
                postSideEffect(SessionSideEffect.ShowToast(connectionErrorText(message)))
                return@answerPrompt
            }
        currentCoroutineContext().ensureActive()
        if (!attempts.owns(owner, null)) return@answerPrompt
        opener.open(
            hostId = pending.hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
            attemptOwner = owner,
        )
    }

    fun dismissVncAuth() = answerPrompt(SessionConnectionAttempts.Prompt.VNC) { owner ->
        reduce {
            if (!attempts.owns(owner, null)) return@reduce state
            state.copy(
                connection = state.connection.copy(
                    pendingVncAuth = null,
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    errorMessage = uiText(Res.string.msg_connection_cancelled_credentials_were_not_provid),
                ),
            )
        }
        if (!attempts.owns(owner, null)) return@answerPrompt
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

    fun submitRdpPassword(password: String, username: String, domain: String?) =
        answerPrompt(SessionConnectionAttempts.Prompt.RDP) { owner ->
            val pending = state.connection.pendingRdpAuth ?: return@answerPrompt
            val profile = runtime.lastProfile ?: sessionConnect.resolveProfile(pending.hostId)
            val config = configRepository.getConfig()
            val streaming = config.streaming
            val qualityProfile = StreamQualityProfiles.resolve(streaming)
            reduce {
                if (!attempts.owns(owner, null)) return@reduce state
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
                    if (!attempts.offerPrompt(owner, SessionConnectionAttempts.Prompt.RDP)) return@answerPrompt
                    reduce {
                        if (!attempts.owns(owner, null)) return@reduce state
                        state.copy(
                            connection = state.connection.copy(
                                connectionStatus = ConnectionStatus.ERROR,
                                errorMessage = connectionErrorText(message),
                                pendingRdpAuth = pending,
                            ),
                        )
                    }
                    if (!attempts.owns(owner, null)) return@answerPrompt
                    postSideEffect(SessionSideEffect.ShowToast(connectionErrorText(message)))
                    return@answerPrompt
                }
            currentCoroutineContext().ensureActive()
            if (!attempts.owns(owner, null)) return@answerPrompt
            opener.open(
                hostId = pending.hostId,
                profile = profile,
                negotiated = negotiated,
                streaming = streaming,
                qualityProfile = qualityProfile,
                attemptOwner = owner,
            )
        }

    fun dismissRdpAuth() = answerPrompt(SessionConnectionAttempts.Prompt.RDP) { owner ->
        reduce {
            if (!attempts.owns(owner, null)) return@reduce state
            state.copy(
                connection = state.connection.copy(
                    pendingRdpAuth = null,
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    errorMessage = uiText(Res.string.msg_connection_cancelled_credentials_were_not_provid),
                ),
            )
        }
        if (!attempts.owns(owner, null)) return@answerPrompt
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

    fun confirmCertTrust() = answerPrompt(SessionConnectionAttempts.Prompt.CERTIFICATE) { owner ->
        val pending = state.connection.pendingCertTrust ?: return@answerPrompt
        val negotiated = opener.pendingNegotiated ?: return@answerPrompt
        val profile = runtime.lastProfile ?: return@answerPrompt
        configRepository.updateConfig { current ->
            if (!attempts.owns(owner, null)) return@updateConfig current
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
            if (!attempts.owns(owner, null)) return@reduce state
            state.copy(
                connection = state.connection.copy(
                    pendingCertTrust = null,
                ),
            )
        }
        val streaming = configRepository.getConfig().streaming
        val qualityProfile = StreamQualityProfiles.resolve(streaming)
        currentCoroutineContext().ensureActive()
        if (!attempts.owns(owner, null)) return@answerPrompt
        opener.open(
            hostId = pending.hostId,
            profile = profile,
            negotiated = negotiated,
            streaming = streaming,
            qualityProfile = qualityProfile,
            attemptOwner = owner,
        )
    }

    fun rejectCertTrust() = answerPrompt(SessionConnectionAttempts.Prompt.CERTIFICATE) { owner ->
        opener.pendingNegotiated = null
        reduce {
            if (!attempts.owns(owner, null)) return@reduce state
            state.copy(
                connection = state.connection.copy(
                    pendingCertTrust = null,
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                    errorMessage = uiText(Res.string.msg_connection_cancelled_host_certificate_was_not),
                ),
            )
        }
        if (!attempts.owns(owner, null)) return@answerPrompt
        interactionLogger.clearSessionContext()
        postSideEffect(SessionSideEffect.Disconnected)
    }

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
}
