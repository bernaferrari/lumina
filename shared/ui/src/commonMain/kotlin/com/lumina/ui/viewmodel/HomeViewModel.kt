package com.lumina.ui.viewmodel

import com.lumina.connectivity.ConnectionMode
import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.relay.RelayBootstrapClient
import com.lumina.connectivity.relay.RelayConnectivityException
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.connectivity.relay.isRelayDeviceId
import com.lumina.connectivity.relay.syncRelayBootstrap
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.HostOnlineStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.SavedHost
import com.lumina.domain.model.StreamQualityPreset
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.VncMachine
import com.lumina.domain.model.isImplemented
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.repository.SavedHostRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.PinHasher
import com.lumina.domain.usecase.GenerateInvitationUseCase
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.preview.HostPreviewStore
import com.lumina.ui.relay.RelayDevicePresence
import com.lumina.ui.viewmodel.home.HomeConnectCoordinator
import com.lumina.ui.viewmodel.home.HomeMachinesCoordinator
import com.lumina.ui.viewmodel.home.HomeSettingsCoordinator
import com.lumina.ui.viewmodel.home.withDiscoveredHosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.koin.core.annotation.Factory
import org.koin.core.annotation.Named
import org.orbitmvi.orbit.OrbitContainer
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import org.orbitmvi.orbit.syntax.Syntax
import kotlin.time.Clock

@Factory
class HomeViewModel(
    private val connectivity: ConnectivityManager,
    private val configRepository: ConfigRepository,
    private val homeSettings: HomeSettingsCoordinator,
    private val homeConnect: HomeConnectCoordinator,
    private val hostRepository: HostRepository,
    private val savedHostRepository: SavedHostRepository,
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val generateInvitation: GenerateInvitationUseCase,
    private val relayBootstrapClient: RelayBootstrapClient,
    private val relayPresence: RelayDevicePresence,
    private val hostPreviewStore: HostPreviewStore,
    private val interactionLogger: InteractionLogger,
    private val sessionRepository: SessionRepository,
    rdpMachineStore: RdpMachineStore,
    private val credentialVault: CredentialVault,
    private val pairingImport: PairingImportCoordinator,
    @Named("main") parentScope: CoroutineScope,
) : OrbitContainerHost<HomeState, HomeState, HomeSideEffect> {
    private val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)
    override val container: OrbitContainer<HomeState, HomeState, HomeSideEffect> =
        scope.orbitContainer(HomeState())

    private var autoConnectAttempted = false
    private var closed = false
    private var pendingPairingRaw: String? = null
    private val supportCodeConnectGate = kotlinx.coroutines.sync.Mutex()

    /** Machine CRUD and saved-host removal, mirroring the session-side controllers. */
    private val machines =
        HomeMachinesCoordinator(
            host = this,
            homeConnect = homeConnect,
            sessionRepository = sessionRepository,
            rdpMachineStore = rdpMachineStore,
            rediscoverHosts = { discoverHosts(showErrors = false) },
        )

    /** Release every collector and poller owned by this factory-scoped model. */
    fun close() {
        if (closed) return
        closed = true
        lifecycleJob.cancel()
    }

    init {
        scope.launch {
            try {
                val overrides = sessionRepository.getProfiles().distinctBy { it.hostId }.mapNotNull { profile ->
                    profile.preferredTransportOverride?.let { profile.hostId to it }
                }.toMap()
                intent { reduce { state.copy(transportOverrides = overrides + state.transportOverrides) } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                intent { postSideEffect(HomeSideEffect.ShowMessage("Couldn’t load saved connection preferences.")) }
            }
        }
        scope.launch {
            machines.refreshVncMachines()
            machines.refreshRdpMachines()
        }
        scope.launch {
            hostRepository.observeHosts().collectLatest { hosts ->
                intent {
                    reduce { state.withDiscoveredHosts(hosts) }
                }
            }
        }
        scope.launch {
            savedHostRepository.observeSavedHosts().collectLatest { book ->
                intent { reduce { state.copy(addressBook = book) } }
            }
        }
        scope.launch {
            configRepository.observeConfig().collect { config ->
                intent {
                    reduce {
                        state.copy(
                            settings = config.toHomeSettingsState(),
                            relayUrl = config.connectivity.relayUrl,
                            relayDeviceId = config.connectivity.relayDeviceId,
                            relayDevicePassword = config.connectivity.relayDevicePassword,
                            relayDeviceName = config.connectivity.relayDeviceName,
                            configHydrated = true,
                        )
                    }
                }
                relayPresence.ensureRegistered()
                    .onFailure { error ->
                        intent { reduce { state.copy(relayError = error.message ?: "Couldn’t reach the connection server.") } }
                    }
                relayPresence.startHostStatusPolling(config)
                relayPresence.refreshStatusPollHostIds(relayHostIds())
            }
        }
        scope.launch {
            connectivity.observeConnectionState().collect { connection ->
                intent {
                    reduce {
                        state.copy(
                            connectionMode = connection.mode,
                            tailscaleActive = connection.mode == ConnectionMode.TAILSCALE,
                        )
                    }
                }
            }
        }
        scope.launch {
            val config = configRepository.getConfig()
            intent {
                reduce {
                    val settings = config.toHomeSettingsState()
                    val welcome =
                        settings.lastConnectedHostName?.let { name ->
                            "Welcome back — continue with $name or find another device."
                        } ?: "Find your computers and phones on this network."
                    state.copy(
                        settings = settings,
                        statusMessage = welcome,
                    )
                }
            }

            val lastHostId = config.viewer.lastConnectedHostId
            if (config.app.autoConnectEnabled && !lastHostId.isNullOrBlank() && !autoConnectAttempted) {
                autoConnectAttempted = true
                // Discovery failures are reported into state, not thrown; the registry
                // may still resolve the host via Tailscale or saved endpoints.
                intent { refreshDiscovery(showErrors = false, force = true) }.join()
                attemptAutoConnect(lastHostId, config.viewer.lastConnectedHostName)
                return@launch
            }

            if (config.connectivity.mdnsDiscovery) {
                discoverHosts(showErrors = false)
            }
        }
    }

    /**
     * Single guarded entry for discovery scans. Background refreshes
     * ([force] = false) respect an in-flight scan; user-initiated refreshes force
     * a new scan, which supersedes any stale one inside the connectivity layer
     * instead of waiting for it. Host lists themselves are owned by the
     * observeHosts collector — this only flips isDiscovering and the status
     * messages around the scan.
     */
    private suspend fun Syntax<HomeState, HomeSideEffect>.refreshDiscovery(
        showErrors: Boolean,
        localOnly: Boolean = false,
        force: Boolean = false,
    ) {
        if (!force && state.isDiscovering) return
        interactionLogger.action("screen.home", "hosts.discover")
        reduce { state.copy(isDiscovering = true, discoveryError = null, statusMessage = "Looking for your computers…") }
        try {
            state.relayUrl?.takeUnless { localOnly }?.let { url ->
                runCatching { syncRelayBootstrap(url, relayBootstrapClient, configRepository) }
            }
            val hosts = connectivity.discoverHosts(forceLocalDiscovery = showErrors || localOnly, localOnly = localOnly)
            hostPreviewStore.warmCache(hosts.map { it.id })
            val message =
                when {
                    hosts.isEmpty() -> "Nothing found yet. Open Lumina on the device you want, then try again."
                    else -> ""
                }
            reduce { state.copy(isDiscovering = false, statusMessage = message) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            reduce {
                state.copy(
                    isDiscovering = false,
                    discoveryError = e.message ?: "Nearby search is unavailable. Try again.",
                    statusMessage = "Couldn’t find computers. Try again in a moment.",
                )
            }
            if (showErrors) {
                postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Something went wrong. Try again."))
            }
        }
    }

    fun discoverHosts(showErrors: Boolean = true, localOnly: Boolean = false) = intent {
        // A user-visible scan forces a fresh generation; background scans yield to one.
        refreshDiscovery(showErrors = showErrors, localOnly = localOnly, force = showErrors)
    }

    fun enableTailscale() = intent {
        connectivity
            .enableTailscale()
            .onSuccess {
                val config = homeSettings.update { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = true)) }
                refreshDiscovery(showErrors = false, force = true)
                reduce {
                    state.copy(
                        tailscaleActive = true,
                        settings = config.toHomeSettingsState(),
                        statusMessage = "Tailscale is on — you can connect from anywhere.",
                    )
                }
                postSideEffect(HomeSideEffect.ShowMessage("Tailscale is ready."))
            }.onFailure { error ->
                val config = homeSettings.update { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = false)) }
                reduce {
                    state.copy(
                        tailscaleActive = false,
                        settings = config.toHomeSettingsState(),
                    )
                }
                postSideEffect(HomeSideEffect.ShowMessage(error.message ?: "Tailscale isn’t available on this device."))
            }
    }

    fun onReturnedFromSession() = intent {
        interactionLogger.lifecycle("returned_from_session")
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                isAutoConnecting = false,
            )
        }
        if (state.settings.autoFindDevices) {
            discoverHosts(showErrors = false)
        }
    }

    fun configureRelayUrl(url: String) = intent {
        val normalized = homeConnect.normalizeRelayUrl(url) ?: return@intent
        val applied = homeConnect.applyRelayUrl(normalized)
        val settings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                relayUrl = applied,
                settings = settings,
            )
        }
        discoverHosts(showErrors = false)
    }

    fun clearRelayUrl() = intent {
        homeConnect.clearRelay()
        relayPresence.clearPresence()
        val settings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                relayUrl = null,
                settings = settings,
                statusMessage = "Connection server removed. Computers on your network still connect.",
            )
        }
        postSideEffect(HomeSideEffect.ShowMessage("Connection server removed"))
    }

    /** Saves a relay URL and completes host registration before onboarding advances. */
    suspend fun configureRelayForHost(url: String): Result<Unit> {
        val normalized = homeConnect.normalizeRelayUrl(url)
            ?: return Result.failure(IllegalArgumentException("Enter the server address, starting with https://"))
        return runCatching {
            val applied = homeConnect.applyRelayUrl(normalized)
            val settings = configRepository.getConfig().toHomeSettingsState()
            intent {
                reduce {
                    state.copy(
                        relayUrl = applied,
                        settings = settings,
                    )
                }
            }
            relayPresence.ensureRegistered().getOrThrow()
            check(!configRepository.getConfig().connectivity.relayDeviceId.isNullOrBlank()) {
                "The connection server didn’t accept this device. Check the address and try again."
            }
        }
    }

    fun connectToRelayWithSupportCode(code: String, inlineFeedback: Boolean = true): Job {
        // A one-time code must not be consumed twice by a rapid Enter/click pair.
        if (closed || !supportCodeConnectGate.tryLock()) return scope.launch { }
        val request = intent {
            val trimmed = homeConnect.validateSupportCode(code)
            if (trimmed == null) {
                val message = "Enter the 6-digit support code."
                reduce { state.copy(supportCodeError = message) }
                if (!inlineFeedback) postSideEffect(HomeSideEffect.ShowMessage(message))
                return@intent
            }
            val relayUrl = state.relayUrl ?: configRepository.getConfig().connectivity.relayUrl
            if (relayUrl.isNullOrBlank()) {
                val message = "Add a connection server in Settings first."
                reduce { state.copy(supportCodeError = message) }
                if (!inlineFeedback) postSideEffect(HomeSideEffect.ShowMessage(message))
                return@intent
            }
            reduce { state.copy(connectionStatus = ConnectionStatus.CONNECTING, supportCodeBusy = true, supportCodeError = null) }
            try {
                val conn = homeConnect.connectWithSupportCode(relayUrl, trimmed)
                postSideEffect(HomeSideEffect.NavigateToSession(conn.deviceId))
                reduce {
                    state.copy(
                        supportCodeBusy = false,
                        supportCodeLaunchRevision = state.supportCodeLaunchRevision + 1,
                    )
                }
            } catch (cancelled: CancellationException) {
                reduce { state.copy(connectionStatus = ConnectionStatus.DISCONNECTED, supportCodeBusy = false) }
                throw cancelled
            } catch (error: Exception) {
                val message = if (error is RelayConnectivityException) {
                    "Couldn’t reach the connection server. Check your internet connection and try again."
                } else {
                    "That code didn’t work. Try again, or ask for a fresh code."
                }
                reduce { state.copy(connectionStatus = ConnectionStatus.DISCONNECTED, supportCodeBusy = false, supportCodeError = message) }
                if (!inlineFeedback) postSideEffect(HomeSideEffect.ShowMessage(message))
            }
        }
        request.invokeOnCompletion { supportCodeConnectGate.unlock() }
        return request
    }

    fun clearSupportCodeFeedback() = intent {
        if (!state.supportCodeBusy) reduce { state.copy(supportCodeError = null) }
    }

    fun removeSavedHost(hostId: String) = machines.removeSavedHost(hostId)

    fun setSavedHostTransport(hostId: String, preference: TransportPreference) = intent {
        val host =
            hostRepository.getHost(hostId)
                ?: state.savedHosts.find { it.id == hostId }
                ?: state.hosts.find { it.id == hostId }
        val displayName = host?.displayName ?: hostId
        homeConnect.setSavedHostTransport(hostId, preference, displayName)
        reduce { state.copy(transportOverrides = state.transportOverrides + (hostId to preference)) }
        postSideEffect(HomeSideEffect.ShowMessage(homeConnect.transportSavedMessage(preference)))
    }

    fun renameSavedHost(hostId: String, displayName: String) = intent {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) return@intent
        homeConnect.renameSavedHost(hostId, trimmed)
        postSideEffect(HomeSideEffect.ShowMessage("Renamed to $trimmed"))
        discoverHosts(showErrors = false)
    }

    /** Add (or replace) a manual address-book entry from the Address Book screen. */
    fun addSavedHost(hostId: String, displayName: String, platform: Platform, notes: String, colorHex: String?) = intent {
        val trimmedId = hostId.trim()
        val trimmedName = displayName.trim().ifEmpty { trimmedId }
        if (trimmedId.isEmpty()) return@intent
        interactionLogger.action("screen.address_book", "address_book.add", mapOf("host_id" to trimmedId))
        val now = Clock.System.now().toString()
        val existing = state.addressBook.find { it.hostId == trimmedId }
        savedHostRepository.upsert(
            SavedHost(
                id = existing?.id ?: trimmedId,
                hostId = trimmedId,
                displayName = trimmedName,
                platform = platform,
                lastConnected = existing?.lastConnected ?: now,
                notes = notes.trim(),
                colorHex = colorHex,
                iconEmoji = existing?.iconEmoji,
            ),
        )
        postSideEffect(HomeSideEffect.ShowMessage("Saved $trimmedName"))
    }

    /** Edit an existing address-book entry (notes / color / display name / platform). */
    fun updateSavedHost(host: SavedHost) = intent {
        interactionLogger.action("screen.address_book", "address_book.update", mapOf("host_id" to host.hostId))
        savedHostRepository.upsert(host)
        postSideEffect(HomeSideEffect.ShowMessage("Updated ${host.displayName}"))
    }

    fun removeFromAddressBook(id: String) = intent {
        interactionLogger.action("screen.address_book", "address_book.delete", mapOf("id" to id))
        savedHostRepository.delete(id)
        postSideEffect(HomeSideEffect.ShowMessage("Removed from address book"))
    }

    /** Connect straight from an address-book entry, refreshing [SavedHost.lastConnected]. */
    fun connectToSavedHost(host: SavedHost) = intent {
        connectToHost(
            host.hostId,
            displayNameOverride = host.displayName,
        )
    }

    suspend fun createHostSupportCode(): String? = homeConnect.createHostSupportCode()

    /**
     * Rotates this device's relay password via `?rotate_password=true`, persists
     * the new credential, and surfaces it once. The rotation runs under
     * [RelayDevicePresence]'s registration mutex so a concurrent register/refresh
     * cannot race the invalidated credential, and the new password is persisted
     * (with retries) before this returns — the server already invalidated the old
     * one, so losing the new one means re-registering. Returns the new plaintext
     * password, or null on failure (an error side effect is posted in that case).
     */
    suspend fun rotateHostPassword(): String? {
        val config = configRepository.getConfig()
        val relayUrl = config.connectivity.relayUrl?.takeIf { it.isNotBlank() }
        val deviceId = config.connectivity.relayDeviceId?.takeIf { it.isNotBlank() }
        val password = config.connectivity.relayDevicePassword?.takeIf { it.isNotBlank() }
        if (relayUrl == null || deviceId == null || password == null) {
            intent { postSideEffect(HomeSideEffect.ShowMessage("Add a connection server in Settings › Connections first.")) }
            return null
        }
        return try {
            val newPassword = relayPresence.withRegistration {
                relayDeviceRegistry.rotatePassword(relayUrl, deviceId, password)
            }
            if (!persistRotatedPassword(newPassword)) {
                intent {
                    reduce {
                        state.copy(
                            relayError = "password rotated but not saved — re-register required",
                        )
                    }
                    postSideEffect(
                        HomeSideEffect.ShowMessage(
                            "Password rotated but not saved — open Settings and re-register this device with the relay.",
                        ),
                    )
                }
                null
            } else {
                intent { reduce { state.copy(relayDevicePassword = newPassword) } }
                newPassword
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            intent { postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Couldn’t rotate password.")) }
            null
        }
    }

    /**
     * The relay invalidated the old password the moment it answered the rotate, so
     * the new one must be durable before [rotateHostPassword] returns. Retries the
     * persist a bounded number of times; false means the credential is lost and the
     * device must re-register.
     */
    private suspend fun persistRotatedPassword(newPassword: String): Boolean {
        repeat(ROTATION_PERSIST_ATTEMPTS) { attempt ->
            try {
                configRepository.updateConfig { current ->
                    current.copy(
                        connectivity = current.connectivity.copy(relayDevicePassword = newPassword),
                    )
                }
                return true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (attempt + 1 < ROTATION_PERSIST_ATTEMPTS) {
                    delay(ROTATION_PERSIST_RETRY_DELAY_MS)
                }
            }
        }
        return false
    }

    /** Opens the share-invitation dialog and generates a fresh deep link from this device's relay registration. */
    fun openInvitationDialog() = intent {
        reduce {
            state.copy(
                invitationDialogVisible = true,
                isGeneratingInvitation = true,
                invitationUrl = null,
                invitationWebUrl = null,
            )
        }
        val result = relayDeviceRegistry.createInvitation()
        result.fold(
            onSuccess = { invitation ->
                val url = generateInvitation(invitation)
                val webUrl = generateInvitation.webUrl(invitation)
                reduce {
                    state.copy(
                        invitationUrl = url,
                        invitationWebUrl = webUrl,
                        isGeneratingInvitation = false,
                    )
                }
                if (url == null) {
                    postSideEffect(
                        HomeSideEffect.ShowMessage("Invitation links need a connection server. Add one in Settings › Connections."),
                    )
                }
            },
            onFailure = { error ->
                reduce { state.copy(isGeneratingInvitation = false, invitationDialogVisible = false) }
                // Internal registry reasons ("not registered", "missing token") mean nothing to
                // a person; they all come down to the connection server.
                postSideEffect(
                    HomeSideEffect.ShowMessage(
                        "Couldn’t create an invitation link. Check the connection server in Settings › Connections.",
                    ),
                )
            },
        )
    }

    fun closeInvitationDialog() = intent {
        reduce { state.copy(invitationDialogVisible = false) }
    }

    /**
     * Consumes an inbound invitation deep link (`lumina://connect?…` or
     * `https://relay/#deviceId=…`): parses it and exposes
     * the invitation as [HomeState.pendingInvitation] so the connect form pre-fills.
     * Returns true when [raw] was a recognized invitation link.
     */
    fun consumeInvitationDeepLink(raw: String) = intent {
        val invitation = homeConnect.parseInvitationDeepLink(raw) ?: return@intent
        reduce { state.copy(pendingInvitation = invitation) }
    }

    fun acceptPendingInvitation() = intent {
        val invitation = state.pendingInvitation ?: return@intent
        val supportCode = invitation.supportCode
        if (supportCode.isNullOrBlank() && invitation.password.isNullOrBlank()) {
            postSideEffect(HomeSideEffect.ShowMessage("This invitation has no access code. Ask for a fresh link."))
            return@intent
        }
        val accepted = try {
            homeConnect.applyInvitation(invitation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            postSideEffect(HomeSideEffect.ShowMessage("This invitation didn’t work. Ask for a new one."))
            return@intent
        }
        reduce { state.copy(pendingInvitation = null, relayUrl = accepted.relayUrl ?: state.relayUrl) }
        if (!supportCode.isNullOrBlank()) {
            connectToRelayWithSupportCode(supportCode, inlineFeedback = false)
        } else {
            connectToRelayDevice(invitation.deviceId, invitation.password.orEmpty())
        }
    }

    fun clearPendingInvitation() = intent {
        reduce { state.copy(pendingInvitation = null) }
    }

    fun previewPairing(raw: String) = intent {
        pendingPairingRaw = raw
        reduce { state.copy(pairingPreview = null, pairingError = null, pairingBusy = true) }
        pairingImport.previewPairing(raw).fold(
            onSuccess = { preview ->
                reduce { state.copy(pairingPreview = preview, pairingBusy = false) }
            },
            onFailure = { error ->
                val message = error.message ?: "Invalid pairing link"
                reduce { state.copy(pairingError = message, pairingBusy = false) }
                postSideEffect(HomeSideEffect.ShowMessage(message))
            },
        )
    }

    fun confirmPairing() = intent {
        val raw = pendingPairingRaw
        if (raw.isNullOrBlank() || state.pairingPreview == null) return@intent
        reduce { state.copy(pairingBusy = true, pairingError = null) }
        pairingImport.importPairing(raw).fold(
            onSuccess = { host ->
                pendingPairingRaw = null
                reduce { state.copy(pairingPreview = null, pairingBusy = false) }
                connectToHost(host.id)
            },
            onFailure = { error -> reduce { state.copy(pairingError = error.message ?: "Couldn’t import pairing", pairingBusy = false) } },
        )
    }

    fun dismissPairing() = intent {
        pendingPairingRaw = null
        reduce { state.copy(pairingPreview = null, pairingError = null, pairingBusy = false) }
    }

    fun connectToRelayDevice(deviceId: String, password: String) = intent {
        val trimmedId = homeConnect.validateRelayDeviceId(deviceId)
        if (trimmedId == null) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter a 9-digit Lumina ID."))
            return@intent
        }
        val trimmedPassword = password.trim()
        if (trimmedPassword.isEmpty()) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter the device password."))
            return@intent
        }
        interactionLogger.action(
            "screen.home",
            "host.connect_relay",
            mapOf("device_id" to trimmedId),
        )
        val displayName =
            state.hosts.find { it.id == trimmedId }?.displayName
                ?: state.savedHosts.find { it.id == trimmedId }?.displayName
                ?: trimmedId
        homeConnect.prepareRelayDeviceConnect(trimmedId, trimmedPassword, displayName)
        val freshSettings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = freshSettings,
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(trimmedId))
    }

    fun cancelSessionLaunch() = intent {
        reduce { state.copy(connectionStatus = ConnectionStatus.DISCONNECTED) }
    }

    fun connectToAddress(address: String) = intent {
        val trimmed = homeConnect.validateManualAddress(address)
        if (trimmed == null) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter an IP address or hostname."))
            return@intent
        }
        interactionLogger.action("screen.home", "host.connect_manual", mapOf("address" to trimmed))
        homeConnect.prepareAddressConnect(trimmed)
        val freshSettings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = freshSettings,
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(trimmed))
    }

    /** Relay readiness copy for host/onboarding surfaces (Settings, share sheet). */
    suspend fun relayOnboardingStatus() = homeConnect.relayOnboardingHint(configRepository.getConfig())

    fun openAddVncMachineSheet() = intent {
        reduce { state.copy(addVncMachineSheetVisible = true) }
    }

    fun closeAddVncMachineSheet() = intent {
        reduce { state.copy(addVncMachineSheetVisible = false) }
    }

    fun saveVncMachine(machine: VncMachine) = machines.saveVncMachine(machine)

    fun deleteVncMachine(machine: VncMachine) = machines.deleteVncMachine(machine)

    fun connectToVncMachine(machine: VncMachine) = intent {
        interactionLogger.action(
            "screen.home",
            "vnc.connect",
            mapOf("host_id" to machine.hostEndpointId(), "name" to machine.name),
        )
        homeConnect.prepareVncConnect(machine)
        val freshSettings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = freshSettings,
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(machine.hostEndpointId()))
    }

    fun openAddRdpMachineSheet() = intent {
        reduce { state.copy(addRdpMachineSheetVisible = true) }
    }

    fun closeAddRdpMachineSheet() = intent {
        reduce { state.copy(addRdpMachineSheetVisible = false) }
    }

    fun saveRdpMachine(machine: RdpMachine, password: String? = null) = machines.saveRdpMachine(machine, password)

    fun deleteRdpMachine(machine: RdpMachine) = machines.deleteRdpMachine(machine)

    fun wakeVncMachine(machine: VncMachine) = intent {
        postSideEffect(
            HomeSideEffect.ShowMessage(
                homeConnect.wakeMessage(machine.name, machine.wakeMacAddress, machine.host),
            ),
        )
    }

    fun wakeRdpMachine(machine: RdpMachine) = intent {
        postSideEffect(
            HomeSideEffect.ShowMessage(
                homeConnect.wakeMessage(machine.name, machine.wakeMacAddress, machine.host),
            ),
        )
    }

    fun connectToRdpMachine(machine: RdpMachine) = intent {
        interactionLogger.action(
            "screen.home",
            "rdp.connect",
            mapOf("host_id" to machine.hostEndpointId(), "name" to machine.name),
        )
        homeConnect.prepareRdpConnect(machine)
        val freshSettings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = freshSettings,
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(machine.hostEndpointId()))
    }

    fun connectToHost(hostId: String, companionMode: Boolean = false, displayNameOverride: String? = null) = intent {
        val host = (state.hosts + state.savedHosts).find { it.id == hostId } ?: hostRepository.getHost(hostId)
        val displayName = displayNameOverride?.takeIf { it.isNotBlank() } ?: host?.displayName ?: hostId
        interactionLogger.setSessionContext(hostId = hostId)
        interactionLogger.action("screen.home", "host.connect", mapOf("host_id" to hostId, "host_name" to displayName))
        homeConnect.prepareHostConnect(hostId, displayName, host)
        // Auto-save: every connect adds/refreshes the host in the address book, preserving any
        // user-edited notes / color / icon while refreshing display name, platform, lastConnected.
        val existingEntry = state.addressBook.find { it.hostId == hostId }
        savedHostRepository.upsert(
            SavedHost(
                id = existingEntry?.id ?: hostId,
                hostId = hostId,
                displayName = displayName,
                platform = host?.platform ?: existingEntry?.platform ?: Platform.WEB,
                lastConnected = Clock.System.now().toString(),
                notes = existingEntry?.notes.orEmpty(),
                colorHex = existingEntry?.colorHex,
                iconEmoji = existingEntry?.iconEmoji,
            ),
        )
        val freshSettings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = freshSettings,
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(hostId, companionMode))
    }

    private fun attemptAutoConnect(hostId: String, hostName: String?) = intent {
        val label = hostName?.takeIf { it.isNotBlank() } ?: "your computer"
        reduce {
            state.copy(
                isAutoConnecting = true,
                connectionStatus = ConnectionStatus.CONNECTING,
                statusMessage = "Opening $label…",
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(hostId))
        reduce { state.copy(isAutoConnecting = false) }
    }

    fun openSettings() = intent {
        interactionLogger.action("screen.home", "settings.open")
        reduce { state.copy(settingsVisible = true) }
    }

    fun closeSettings() = intent {
        interactionLogger.action("sheet.settings", "settings.close")
        reduce { state.copy(settingsVisible = false) }
    }

    /**
     * Dismisses the first-run onboarding wizard permanently by persisting
     * [com.lumina.domain.model.AppSettings.onboardingCompleted]. Called both
     * when the user finishes the wizard and when they tap Skip on any step.
     */
    fun completeOnboarding() = intent {
        interactionLogger.action("screen.home", "onboarding.complete")
        persistSetting { it.copy(app = it.app.copy(onboardingCompleted = true)) }
    }

    fun exportSettingsYaml() = intent {
        interactionLogger.action("sheet.settings", "config.export_yaml")
        val yaml = configRepository.exportToYaml()
        postSideEffect(HomeSideEffect.CopyConfigYaml(yaml))
    }

    fun setAutoFindDevices(enabled: Boolean) = intent {
        persistSetting { it.copy(connectivity = it.connectivity.copy(mdnsDiscovery = enabled)) }
        if (enabled) discoverHosts(showErrors = false)
    }

    fun setTailscaleEnabled(enabled: Boolean) = intent {
        if (enabled) {
            enableTailscale()
        } else {
            val config = homeSettings.update { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = false)) }
            reduce {
                state.copy(
                    tailscaleActive = false,
                    settings = config.toHomeSettingsState(),
                )
            }
        }
    }

    fun setStreamQualityPreset(preset: StreamQualityPreset) = intent {
        val enableColor = state.settings.highQualityColor
        persistSetting { config ->
            config.copy(
                streaming = config.streaming.copy(
                    qualityPreset = preset,
                    wideColorEnabled = enableColor,
                ),
            )
        }
    }

    fun setRequirePin(enabled: Boolean) = intent {
        persistSetting { config ->
            config.copy(
                security = config.security.copy(
                    requirePin = enabled,
                    pinHash = if (enabled) config.security.pinHash else null,
                ),
            )
        }
    }

    fun setTransportPreference(preference: TransportPreference) = intent {
        if (!preference.isImplemented()) {
            postSideEffect(HomeSideEffect.ShowMessage("This transport is not available yet on this device."))
            return@intent
        }
        persistSetting { it.copy(app = it.app.copy(transportPreference = preference)) }
    }

    fun removeTrustedHost(hostId: String) = intent {
        persistSetting { config ->
            config.copy(
                security =
                config.security.copy(
                    trustedHosts =
                    config.security.trustedHosts.filterNot {
                        it.equals(hostId, ignoreCase = true)
                    },
                ),
            )
        }
    }

    fun trustLastConnectedHost() = intent {
        val hostId =
            state.settings.lastConnectedHostId
                ?.trim()
                .orEmpty()
        if (hostId.isBlank()) return@intent
        persistSetting { config ->
            val hosts = config.security.trustedHosts
            if (hosts.any { it.equals(hostId, ignoreCase = true) }) {
                config
            } else {
                config.copy(security = config.security.copy(trustedHosts = hosts + hostId))
            }
        }
    }

    fun showCopiedMessage(message: String) = intent {
        postSideEffect(HomeSideEffect.ShowMessage(message))
    }

    fun setAppPin(pin: String) = intent {
        val hash = PinHasher.hash(pin)
        persistSetting { it.copy(security = it.security.copy(requirePin = true, pinHash = hash)) }
        postSideEffect(HomeSideEffect.ShowMessage("PIN saved. Lumina will lock on next launch."))
    }

    fun setAllowCidrList(value: String) = intent {
        val ranges = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        persistSetting { it.copy(security = it.security.copy(allowCidrList = ranges)) }
    }

    fun setHighQualityColor(enabled: Boolean) = intent {
        interactionLogger.state("sheet.settings", "high_quality_color", mapOf("enabled" to enabled.toString()))
        persistSetting { current -> current.copy(streaming = current.streaming.copy(wideColorEnabled = enabled)) }
    }

    fun setSmoothScaling(enabled: Boolean) = intent {
        interactionLogger.state("sheet.settings", "smooth_scaling", mapOf("enabled" to enabled.toString()))
        persistSetting { config -> config.copy(viewer = config.viewer.copy(smoothScaling = enabled)) }
    }

    /**
     * Single persist-and-reduce step for settings setters that need more than a plain
     * config write: applies [persist] to the durable config (via
     * [HomeSettingsCoordinator.update]) and re-derives [HomeSettingsState] from the
     * updated [LuminaConfig] in the same intent.
     */
    private suspend fun Syntax<HomeState, HomeSideEffect>.persistSetting(persist: (LuminaConfig) -> LuminaConfig) {
        val config = homeSettings.update(persist)
        reduce { state.copy(settings = config.toHomeSettingsState()) }
    }

    /**
     * Settings entry point for the settings pages: persists [persist] to the durable
     * config and re-derives [HomeSettingsState] from the result, so the projection is
     * always the one derived from [LuminaConfig] instead of a hand-mirrored copy.
     */
    fun updateSetting(persist: (LuminaConfig) -> LuminaConfig) = intent { persistSetting(persist) }

    /** Ensures relay registration and heartbeat before starting desktop host sharing. */
    suspend fun ensureHostReady(): Result<Unit> = relayPresence.ensureRegistered()

    /** Relay device online status, owned by the process-wide [RelayDevicePresence] singleton. */
    val hostStatuses: StateFlow<Map<String, Boolean>> get() = relayPresence.hostStatuses

    /** Authenticated relay reachability, including last-seen metadata. */
    val hostReachability: StateFlow<Map<String, HostOnlineStatus>> get() = relayPresence.hostReachability

    /** Relay device ids currently shown on the home screen (saved + nearby). */
    private fun relayHostIds(): List<String> {
        val current = container.stateFlow.value
        return (current.savedHosts.asSequence() + current.hosts.asSequence())
            .map { it.id }
            .filter { isRelayDeviceId(it) }
            .distinct()
            .toList()
    }
}

private const val ROTATION_PERSIST_ATTEMPTS = 3

private const val ROTATION_PERSIST_RETRY_DELAY_MS = 250L
