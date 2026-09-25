package com.lumina.ui.viewmodel

import com.lumina.connectivity.ConnectionMode
import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.relay.RelayBootstrapClient
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.connectivity.relay.isRelayDeviceId
import com.lumina.connectivity.relay.syncRelayBootstrap
import com.lumina.connectivity.vnc.VncMachineStore
import com.lumina.connectivity.vnc.toVncMachine
import com.lumina.domain.model.CodecPreference
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.FrameRateCap
import com.lumina.domain.model.FrameRateOption
import com.lumina.domain.model.HostOnlineStatus
import com.lumina.domain.model.HostPowerAction
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.ResolutionCap
import com.lumina.domain.model.SavedHost
import com.lumina.domain.model.StreamQualityPreset
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.VideoCodec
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
import com.lumina.ui.viewmodel.home.HomeConnectionPolicy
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
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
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
    private val vncMachineStore: VncMachineStore,
    private val rdpMachineStore: RdpMachineStore,
    private val credentialVault: CredentialVault,
    private val pairingImport: PairingImportCoordinator,
    @Named("main") parentScope: CoroutineScope,
) : ContainerHost<HomeState, HomeSideEffect> {
    private val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)
    override val container: Container<HomeState, HomeSideEffect> =
        scope.container(HomeState())

    private var autoConnectAttempted = false
    private var closed = false
    private var pendingPairingRaw: String? = null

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
            refreshVncMachines()
            refreshRdpMachines()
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
                            settings = config.toHomeSettings(),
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
                    val settings = config.toHomeSettings()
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
                    statusMessage = "Couldn't find devices. Try again in a moment.",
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
                homeSettings.setTailscaleEnabled(true)
                refreshDiscovery(showErrors = false, force = true)
                reduce {
                    state.copy(
                        tailscaleActive = true,
                        settings = state.settings.copy(tailscaleEnabled = true),
                        statusMessage = "Tailscale is on — you can connect from anywhere.",
                    )
                }
                postSideEffect(HomeSideEffect.ShowMessage("Tailscale is ready."))
            }.onFailure { error ->
                homeSettings.setTailscaleEnabled(false)
                reduce {
                    state.copy(
                        tailscaleActive = false,
                        settings = state.settings.copy(tailscaleEnabled = false),
                    )
                }
                postSideEffect(HomeSideEffect.ShowMessage(error.message ?: "Tailscale isn't available on this device."))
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
        reduce {
            state.copy(
                relayUrl = applied,
                settings = state.settings.copy(relayUrl = applied),
            )
        }
        discoverHosts(showErrors = false)
    }

    fun clearRelayUrl() = intent {
        homeConnect.clearRelay()
        relayPresence.clearPresence()
        reduce {
            state.copy(
                relayUrl = null,
                settings = state.settings.copy(relayUrl = ""),
                statusMessage = "Relay removed. Nearby connections still work.",
            )
        }
        postSideEffect(HomeSideEffect.ShowMessage("Relay removed"))
    }

    /** Saves a relay URL and completes host registration before onboarding advances. */
    suspend fun configureRelayForHost(url: String): Result<Unit> {
        val normalized = homeConnect.normalizeRelayUrl(url)
            ?: return Result.failure(IllegalArgumentException("Enter a valid http:// or https:// relay address."))
        return runCatching {
            val applied = homeConnect.applyRelayUrl(normalized)
            intent {
                reduce {
                    state.copy(
                        relayUrl = applied,
                        settings = state.settings.copy(relayUrl = applied),
                    )
                }
            }
            relayPresence.ensureRegistered().getOrThrow()
            check(!configRepository.getConfig().connectivity.relayDeviceId.isNullOrBlank()) {
                "The relay didn't register this device. Check the address and try again."
            }
        }
    }

    fun connectToRelayWithSupportCode(code: String) = intent {
        val trimmed = homeConnect.validateSupportCode(code)
        if (trimmed == null) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter the 6-digit support code."))
            return@intent
        }
        val relayUrl = state.relayUrl ?: configRepository.getConfig().connectivity.relayUrl
        if (relayUrl.isNullOrBlank()) {
            postSideEffect(HomeSideEffect.ShowMessage("Set a relay URL in Settings first."))
            return@intent
        }
        reduce { state.copy(connectionStatus = ConnectionStatus.CONNECTING) }
        try {
            val conn = homeConnect.connectWithSupportCode(relayUrl, trimmed)
            postSideEffect(HomeSideEffect.NavigateToSession(conn.deviceId))
        } catch (e: Exception) {
            reduce { state.copy(connectionStatus = ConnectionStatus.DISCONNECTED) }
            postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Invalid or expired code"))
        }
    }

    fun removeSavedHost(hostId: String) = intent {
        homeConnect.removeSavedHost(hostId)
        postSideEffect(HomeSideEffect.ShowMessage("Removed from My computers"))
        discoverHosts(showErrors = false)
    }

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
            companionMode = HomeConnectionPolicy.companionModeForHost(host.hostId),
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
            intent { postSideEffect(HomeSideEffect.ShowMessage("Register this device with a relay first.")) }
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
            intent { postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Couldn't rotate password.")) }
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
                    postSideEffect(HomeSideEffect.ShowMessage("Register this device with a relay to share an invitation."))
                }
            },
            onFailure = { error ->
                reduce { state.copy(isGeneratingInvitation = false, invitationDialogVisible = false) }
                postSideEffect(HomeSideEffect.ShowMessage(error.message ?: "Couldn't create invitation."))
            },
        )
    }

    fun closeInvitationDialog() = intent {
        reduce { state.copy(invitationDialogVisible = false) }
    }

    /**
     * Consumes an inbound invitation deep link (`lumina://connect?…` or
     * `https://relay/#deviceId=…`): parses it, persists the relay URL, and exposes
     * the invitation as [HomeState.pendingInvitation] so the connect form pre-fills.
     * Returns true when [raw] was a recognized invitation link.
     */
    fun consumeInvitationDeepLink(raw: String) = intent {
        val invitation = homeConnect.parseInvitationDeepLink(raw) ?: return@intent
        homeConnect.applyInvitation(invitation)
        reduce { state.copy(pendingInvitation = invitation) }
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
                connectToHost(host.id, companionMode = true)
            },
            onFailure = { error -> reduce { state.copy(pairingError = error.message ?: "Couldn't import pairing", pairingBusy = false) } },
        )
    }

    fun dismissPairing() = intent {
        pendingPairingRaw = null
        reduce { state.copy(pairingPreview = null, pairingError = null, pairingBusy = false) }
    }

    fun connectToRelayDevice(deviceId: String, password: String) = intent {
        val trimmedId = homeConnect.validateRelayDeviceId(deviceId)
        if (trimmedId == null) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter a 9-digit device ID."))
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
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = state.settings.copy(lastConnectedHostName = trimmedId),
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
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = state.settings.copy(lastConnectedHostName = trimmed),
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

    fun saveVncMachine(machine: VncMachine) = intent {
        homeConnect.saveVncMachine(machine)
        refreshVncMachines()
        reduce { state.copy(addVncMachineSheetVisible = false) }
        postSideEffect(HomeSideEffect.ShowMessage("Saved ${machine.name}"))
    }

    fun deleteVncMachine(machine: VncMachine) = intent {
        homeConnect.deleteVncMachine(machine)
        refreshVncMachines()
        postSideEffect(HomeSideEffect.ShowMessage("Removed ${machine.name}"))
    }

    fun connectToVncMachine(machine: VncMachine) = intent {
        interactionLogger.action(
            "screen.home",
            "vnc.connect",
            mapOf("host_id" to machine.hostEndpointId(), "name" to machine.name),
        )
        homeConnect.prepareVncConnect(machine)
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = state.settings.copy(lastConnectedHostName = machine.name),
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

    fun saveRdpMachine(machine: RdpMachine, password: String? = null) = intent {
        homeConnect.saveRdpMachine(machine, password)
        refreshRdpMachines()
        reduce { state.copy(addRdpMachineSheetVisible = false) }
        postSideEffect(HomeSideEffect.ShowMessage("Saved ${machine.name}"))
    }

    fun deleteRdpMachine(machine: RdpMachine) = intent {
        homeConnect.deleteRdpMachine(machine)
        refreshRdpMachines()
        postSideEffect(HomeSideEffect.ShowMessage("Removed ${machine.name}"))
    }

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
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = state.settings.copy(lastConnectedHostName = machine.name),
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(machine.hostEndpointId()))
    }

    private suspend fun refreshVncMachines() {
        val machines =
            sessionRepository
                .getProfiles()
                .mapNotNull { it.toVncMachine() }
                .sortedBy { it.name.lowercase() }
        intent {
            reduce { state.copy(vncMachines = machines) }
        }
    }

    private suspend fun refreshRdpMachines() {
        val machines = rdpMachineStore.loadMachines()
        intent {
            reduce { state.copy(rdpMachines = machines) }
        }
    }

    fun connectToHost(
        hostId: String,
        companionMode: Boolean = HomeConnectionPolicy.companionModeForHost(hostId),
        displayNameOverride: String? = null,
    ) = intent {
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
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = state.settings.copy(lastConnectedHostName = displayName),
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
        postSideEffect(
            HomeSideEffect.NavigateToSession(
                hostId,
                companionMode = HomeConnectionPolicy.companionModeForHost(hostId),
            ),
        )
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
        homeSettings.setOnboardingCompleted(true)
        reduce { state.copy(settings = state.settings.copy(onboardingCompleted = true)) }
    }

    fun exportSettingsYaml() = intent {
        interactionLogger.action("sheet.settings", "config.export_yaml")
        val yaml = configRepository.exportToYaml()
        postSideEffect(HomeSideEffect.CopyConfigYaml(yaml))
    }

    fun setAutoFindDevices(enabled: Boolean) = intent {
        homeSettings.setAutoFindDevices(enabled)
        reduce { state.copy(settings = state.settings.copy(autoFindDevices = enabled)) }
        if (enabled) discoverHosts(showErrors = false)
    }

    fun setAutoConnectEnabled(enabled: Boolean) = intent {
        homeSettings.setAutoConnectEnabled(enabled)
        reduce { state.copy(settings = state.settings.copy(autoConnectEnabled = enabled)) }
    }

    fun setTailscaleEnabled(enabled: Boolean) = intent {
        if (enabled) {
            enableTailscale()
        } else {
            homeSettings.setTailscaleEnabled(false)
            reduce {
                state.copy(
                    tailscaleActive = false,
                    settings = state.settings.copy(tailscaleEnabled = false),
                )
            }
        }
    }

    fun setPhoneViewportDefault(enabled: Boolean) = intent {
        homeSettings.setPhoneViewportDefault(enabled)
        reduce { state.copy(settings = state.settings.copy(phoneViewportDefault = enabled)) }
    }

    fun setHostLiveNotification(enabled: Boolean) = intent {
        homeSettings.setHostLiveNotification(enabled)
        reduce { state.copy(settings = state.settings.copy(hostLiveNotification = enabled)) }
    }

    fun setTheme(theme: String) = intent {
        homeSettings.setTheme(theme)
        reduce { state.copy(settings = state.settings.copy(theme = theme)) }
    }

    fun setMatchHostTheme(enabled: Boolean) = intent {
        homeSettings.setMatchHostTheme(enabled)
        reduce { state.copy(settings = state.settings.copy(matchHostTheme = enabled)) }
    }

    fun setAccent(accent: String) = intent {
        homeSettings.setAccent(accent)
        reduce { state.copy(settings = state.settings.copy(accent = accent)) }
    }

    fun setStreamQualityPreset(preset: StreamQualityPreset) = intent {
        val enableColor = state.settings.highQualityColor
        val profile =
            StreamQualityProfiles.resolve(
                configRepository.getConfig().streaming.copy(
                    qualityPreset = preset,
                    wideColorEnabled = enableColor,
                ),
            )
        updateConfig { config ->
            config.copy(
                streaming =
                config.streaming.copy(
                    qualityPreset = preset,
                    wideColorEnabled = enableColor,
                ),
            )
        }
        reduce {
            state.copy(
                settings =
                state.settings.copy(
                    streamQualityPreset = preset,
                    highQualityColor = enableColor,
                    streamQualitySummary = "${profile.label} · ${profile.detailLine}",
                ),
            )
        }
    }

    fun setFrameRateLock(enabled: Boolean) = intent {
        homeSettings.setFrameRateLock(enabled)
        reduce { state.copy(settings = state.settings.copy(frameRateLock = enabled)) }
    }

    fun setRequirePin(enabled: Boolean) = intent {
        updateConfig { config ->
            config.copy(
                security =
                config.security.copy(
                    requirePin = enabled,
                    pinHash = if (enabled) config.security.pinHash else null,
                ),
            )
        }
        reduce { state.copy(settings = state.settings.copy(requirePin = enabled, hasPinSet = enabled && state.settings.hasPinSet)) }
    }

    fun setBiometricUnlock(enabled: Boolean) = intent {
        homeSettings.setBiometricUnlock(enabled)
        reduce { state.copy(settings = state.settings.copy(biometricUnlock = enabled)) }
    }

    fun setAuditLogging(enabled: Boolean) = intent {
        homeSettings.setAuditLogging(enabled)
        reduce { state.copy(settings = state.settings.copy(auditLogging = enabled)) }
    }

    fun setDeveloperMode(enabled: Boolean) = intent {
        homeSettings.setDeveloperMode(enabled)
        reduce { state.copy(settings = state.settings.copy(developerMode = enabled)) }
    }

    fun setMenuBarIconEnabled(enabled: Boolean) = intent {
        homeSettings.setMenuBarIconEnabled(enabled)
        reduce { state.copy(settings = state.settings.copy(menuBarIconEnabled = enabled)) }
    }

    fun setHideDockWhenBackgrounded(enabled: Boolean) = intent {
        homeSettings.setHideDockWhenBackgrounded(enabled)
        reduce { state.copy(settings = state.settings.copy(hideDockWhenBackgrounded = enabled)) }
    }

    fun setTransportPreference(preference: TransportPreference) = intent {
        if (!preference.isImplemented()) {
            postSideEffect(HomeSideEffect.ShowMessage("This transport is not available yet on this device."))
            return@intent
        }
        updateConfig { it.copy(app = it.app.copy(transportPreference = preference)) }
        reduce { state.copy(settings = state.settings.copy(transportPreference = preference)) }
    }

    fun setAutoReconnectSessions(enabled: Boolean) = intent {
        updateConfig { it.copy(app = it.app.copy(autoReconnectSessions = enabled)) }
        reduce { state.copy(settings = state.settings.copy(autoReconnectSessions = enabled)) }
    }

    fun setTurnUrl(value: String) = intent {
        val trimmed = value.trim().ifBlank { null }
        updateConfig { it.copy(connectivity = it.connectivity.copy(turnUrl = trimmed)) }
        reduce { state.copy(settings = state.settings.copy(turnUrl = value.trim())) }
    }

    fun setTurnUsername(value: String) = intent {
        val trimmed = value.trim().ifBlank { null }
        updateConfig { it.copy(connectivity = it.connectivity.copy(turnUsername = trimmed)) }
        reduce { state.copy(settings = state.settings.copy(turnUsername = value.trim())) }
    }

    fun setTurnCredential(value: String) = intent {
        val trimmed = value.trim().ifBlank { null }
        updateConfig { it.copy(connectivity = it.connectivity.copy(turnCredential = trimmed)) }
        reduce { state.copy(settings = state.settings.copy(turnCredential = value.trim())) }
    }

    fun setCollaboration(enabled: Boolean) = intent {
        updateConfig { it.copy(features = it.features.copy(collaboration = enabled)) }
        reduce { state.copy(settings = state.settings.copy(collaboration = enabled)) }
    }

    fun setAiAssist(enabled: Boolean) = intent {
        updateConfig { it.copy(features = it.features.copy(aiAssist = enabled)) }
        reduce { state.copy(settings = state.settings.copy(aiAssist = enabled)) }
    }

    fun setPrinting(enabled: Boolean) = intent {
        updateConfig { it.copy(features = it.features.copy(printing = enabled)) }
        reduce { state.copy(settings = state.settings.copy(printing = enabled)) }
    }

    fun setHotCorners(enabled: Boolean) = intent {
        updateConfig { it.copy(features = it.features.copy(hotCorners = enabled)) }
        reduce { state.copy(settings = state.settings.copy(hotCorners = enabled)) }
    }

    fun setOnDisconnectAction(action: HostPowerAction) = intent {
        updateConfig { it.copy(security = it.security.copy(onDisconnectAction = action)) }
        reduce { state.copy(settings = state.settings.copy(onDisconnectAction = action)) }
    }

    fun addTrustedHost(hostId: String) = intent {
        val normalized = hostId.trim()
        if (normalized.isBlank()) return@intent
        updateConfig { config ->
            val hosts = config.security.trustedHosts
            if (hosts.any { it.equals(normalized, ignoreCase = true) }) {
                config
            } else {
                config.copy(security = config.security.copy(trustedHosts = hosts + normalized))
            }
        }
        reduce {
            val updated = state.settings.trustedHosts.toMutableList()
            if (updated.none { it.equals(normalized, ignoreCase = true) }) {
                updated += normalized
            }
            state.copy(settings = state.settings.copy(trustedHosts = updated))
        }
    }

    fun removeTrustedHost(hostId: String) = intent {
        updateConfig { config ->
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
        reduce {
            state.copy(
                settings =
                state.settings.copy(
                    trustedHosts =
                    state.settings.trustedHosts.filterNot {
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
        updateConfig { config ->
            val hosts = config.security.trustedHosts
            if (hosts.any { it.equals(hostId, ignoreCase = true) }) {
                config
            } else {
                config.copy(security = config.security.copy(trustedHosts = hosts + hostId))
            }
        }
        reduce {
            val updated = state.settings.trustedHosts.toMutableList()
            if (updated.none { it.equals(hostId, ignoreCase = true) }) {
                updated += hostId
            }
            state.copy(settings = state.settings.copy(trustedHosts = updated))
        }
    }

    fun showCopiedMessage(message: String) = intent {
        postSideEffect(HomeSideEffect.ShowMessage(message))
    }

    fun setAppPin(pin: String) = intent {
        val hash = PinHasher.hash(pin)
        updateConfig { it.copy(security = it.security.copy(requirePin = true, pinHash = hash)) }
        reduce {
            state.copy(
                settings = state.settings.copy(requirePin = true, hasPinSet = true),
            )
        }
        postSideEffect(HomeSideEffect.ShowMessage("PIN saved. Lumina will lock on next launch."))
    }

    fun setTargetFps(fps: Int) = intent {
        val option = FrameRateOption.fromFps(fps)
        updateConfig { config ->
            config.copy(streaming = config.streaming.copy(targetFps = option.fps))
        }
        reduce { state.copy(settings = state.settings.copy(targetFps = option.fps)) }
    }

    fun setCodecPreference(preference: CodecPreference) = intent {
        // A concrete choice also drives the negotiation-preferred codec so it takes
        // effect on the next session; AUTO falls back to the system default (AV1).
        val resolvedCodec = preference.toVideoCodec() ?: VideoCodec.AV1
        updateConfig { config ->
            config.copy(
                streaming =
                config.streaming.copy(
                    codecPreference = preference,
                    preferredCodec = resolvedCodec,
                ),
            )
        }
        reduce { state.copy(settings = state.settings.copy(codecPreference = preference)) }
    }

    fun setResolutionCap(cap: ResolutionCap) = intent {
        updateConfig { config ->
            config.copy(streaming = config.streaming.copy(resolutionCap = cap))
        }
        reduce { state.copy(settings = state.settings.copy(resolutionCap = cap)) }
    }

    fun setFrameRateCap(cap: FrameRateCap) = intent {
        updateConfig { config ->
            config.copy(streaming = config.streaming.copy(frameRateCap = cap))
        }
        reduce { state.copy(settings = state.settings.copy(frameRateCap = cap)) }
    }

    fun setAllowCidrList(value: String) = intent {
        val ranges = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        updateConfig { it.copy(security = it.security.copy(allowCidrList = ranges)) }
        reduce { state.copy(settings = state.settings.copy(allowCidrList = value)) }
    }

    fun setMaxSessionMinutes(minutes: Int) = intent {
        updateConfig { it.copy(security = it.security.copy(maxSessionMinutes = minutes)) }
        reduce { state.copy(settings = state.settings.copy(maxSessionMinutes = minutes)) }
    }

    fun setIdleTimeoutMinutes(minutes: Int) = intent {
        updateConfig { it.copy(security = it.security.copy(idleTimeoutMinutes = minutes)) }
        reduce { state.copy(settings = state.settings.copy(idleTimeoutMinutes = minutes)) }
    }

    fun setHighQualityColor(enabled: Boolean) = intent {
        interactionLogger.state("sheet.settings", "high_quality_color", mapOf("enabled" to enabled.toString()))
        val config = configRepository.getConfig()
        val profile =
            StreamQualityProfiles.resolve(
                config.streaming.copy(wideColorEnabled = enabled),
            )
        updateConfig { current ->
            current.copy(streaming = current.streaming.copy(wideColorEnabled = enabled))
        }
        reduce {
            state.copy(
                settings =
                state.settings.copy(
                    highQualityColor = enabled,
                    streamQualitySummary = "${profile.label} · ${profile.detailLine}",
                ),
            )
        }
    }

    fun setSmoothScaling(enabled: Boolean) = intent {
        interactionLogger.state("sheet.settings", "smooth_scaling", mapOf("enabled" to enabled.toString()))
        updateConfig { config ->
            config.copy(viewer = config.viewer.copy(smoothScaling = enabled))
        }
        reduce { state.copy(settings = state.settings.copy(smoothScaling = enabled)) }
    }

    private suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        configRepository.updateConfig(transform)
    }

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
