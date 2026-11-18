package com.lumina.ui.viewmodel

import com.lumina.connectivity.ConnectionMode
import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.relay.RelayBootstrapClient
import com.lumina.connectivity.relay.RelayConnectivityException
import com.lumina.connectivity.relay.RelayDeviceRegistry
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
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.repository.SavedHostRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.usecase.GenerateInvitationUseCase
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.relay.RelayDevicePresence
import com.lumina.ui.relay.relayStatusRoutes
import com.lumina.ui.res.Res
import com.lumina.ui.res.aui_relay_url_required
import com.lumina.ui.res.msg_add_a_connection_server_in_settings
import com.lumina.ui.res.msg_connection_server_removed
import com.lumina.ui.res.msg_connection_server_removed_computers_on_your
import com.lumina.ui.res.msg_couldn_t_find_computers_try_again
import com.lumina.ui.res.msg_couldn_t_load_saved_connection_preferences
import com.lumina.ui.res.msg_couldn_t_reach_the_connection_server
import com.lumina.ui.res.msg_couldn_t_reach_the_connection_server_2
import com.lumina.ui.res.msg_enter_a_9_digit_lumina_id
import com.lumina.ui.res.msg_enter_an_ip_address_or_hostname
import com.lumina.ui.res.msg_enter_the_6_digit_support_code
import com.lumina.ui.res.msg_enter_the_device_password
import com.lumina.ui.res.msg_find_your_computers_and_phones_on
import com.lumina.ui.res.msg_looking_for_your_computers
import com.lumina.ui.res.msg_nearby_search_is_unavailable_try_again
import com.lumina.ui.res.msg_nothing_found_yet_open_lumina_on
import com.lumina.ui.res.msg_opening
import com.lumina.ui.res.msg_removed_from_address_book
import com.lumina.ui.res.msg_renamed_to
import com.lumina.ui.res.msg_saved
import com.lumina.ui.res.msg_something_went_wrong_try_again
import com.lumina.ui.res.msg_tailscale_is_on_you_can_connect
import com.lumina.ui.res.msg_tailscale_is_ready
import com.lumina.ui.res.msg_tailscale_isn_t_available_on_this
import com.lumina.ui.res.msg_that_code_didn_t_work_try
import com.lumina.ui.res.msg_the_connection_server_didn_t_accept
import com.lumina.ui.res.msg_updated
import com.lumina.ui.res.msg_welcome_back_continue_with_or_find
import com.lumina.ui.res.msg_your_computer
import com.lumina.ui.text.UiText
import com.lumina.ui.text.computerDisplayName
import com.lumina.ui.text.resolve
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.home.HomeConnectCoordinator
import com.lumina.ui.viewmodel.home.HomeMachinesCoordinator
import com.lumina.ui.viewmodel.home.HomeSettingsActions
import com.lumina.ui.viewmodel.home.HomeSettingsCoordinator
import com.lumina.ui.viewmodel.home.HomeSharingActions
import com.lumina.ui.viewmodel.home.withDiscoveredHosts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import org.koin.core.annotation.Factory
import org.koin.core.annotation.Named
import org.orbitmvi.orbit.OrbitContainer
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import org.orbitmvi.orbit.syntax.Syntax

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

    /** Settings pages' actions. */
    private val settingsActions =
        HomeSettingsActions(
            host = this,
            homeSettings = homeSettings,
            configRepository = configRepository,
            interactionLogger = interactionLogger,
            discoverHosts = { showErrors -> discoverHosts(showErrors = showErrors) },
            enableTailscale = { enableTailscale() },
        )

    /** Invitation links, pairing imports and relay password rotation. */
    private val sharingActions =
        HomeSharingActions(
            host = this,
            configRepository = configRepository,
            homeConnect = homeConnect,
            relayDeviceRegistry = relayDeviceRegistry,
            relayPresence = relayPresence,
            generateInvitation = generateInvitation,
            pairingImport = pairingImport,
            connectToRelayWithSupportCode = { code -> connectToRelayWithSupportCode(code, inlineFeedback = false) },
            connectToRelayDevice = { deviceId, password -> connectToRelayDevice(deviceId, password) },
            connectToHost = { hostId -> connectToHost(hostId) },
            saveHost = { hostId -> saveComputer(hostId) },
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
                intent { postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_couldn_t_load_saved_connection_preferences))) }
            }
        }
        scope.launch { machines.loadAllMachines() }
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
            }
        }
        scope.launch {
            configRepository.observeConfig().collect {
                relayPresence.ensureRegistered()
                    .onFailure { error ->
                        intent {
                            reduce {
                                state.copy(
                                    relayError =
                                    error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_reach_the_connection_server),
                                )
                            }
                        }
                    }
            }
        }
        scope.launch {
            val inventory = container.stateFlow.map { current ->
                (current.savedHosts.asSequence().map { it.id } + current.hosts.asSequence().map { it.id } +
                    current.addressBook.asSequence().map { it.hostId }).toSet()
            }.distinctUntilChanged()
            combine(configRepository.observeConfig(), inventory) { config, ids -> config to relayStatusRoutes(config, ids) }
                .collect { (config, routes) -> relayPresence.updateHostStatusPolling(config, routes) }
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
                            uiText(Res.string.msg_welcome_back_continue_with_or_find, name)
                        } ?: uiText(Res.string.msg_find_your_computers_and_phones_on)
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
        reduce {
            state.copy(isDiscovering = true, discoveryError = null, statusMessage = uiText(Res.string.msg_looking_for_your_computers))
        }
        try {
            state.relayUrl?.takeUnless { localOnly }?.let { url ->
                runCatching { syncRelayBootstrap(url, relayBootstrapClient, configRepository) }
            }
            val hosts = connectivity.discoverHosts(forceLocalDiscovery = showErrors || localOnly, localOnly = localOnly)
            val message =
                when {
                    hosts.isEmpty() -> uiText(Res.string.msg_nothing_found_yet_open_lumina_on)
                    else -> verbatim("")
                }
            reduce { state.copy(isDiscovering = false, statusMessage = message) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            reduce {
                state.copy(
                    isDiscovering = false,
                    discoveryError = e.message?.let(::verbatim) ?: uiText(Res.string.msg_nearby_search_is_unavailable_try_again),
                    statusMessage = uiText(Res.string.msg_couldn_t_find_computers_try_again),
                )
            }
            if (showErrors) {
                postSideEffect(
                    HomeSideEffect.ShowMessage(
                        e.message?.let(::verbatim) ?: uiText(Res.string.msg_something_went_wrong_try_again),
                    ),
                )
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
                        statusMessage = uiText(Res.string.msg_tailscale_is_on_you_can_connect),
                    )
                }
                postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_tailscale_is_ready)))
            }.onFailure { error ->
                val config = homeSettings.update { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = false)) }
                reduce {
                    state.copy(
                        tailscaleActive = false,
                        settings = config.toHomeSettingsState(),
                    )
                }
                postSideEffect(
                    HomeSideEffect.ShowMessage(
                        error.message?.let(::verbatim) ?: uiText(Res.string.msg_tailscale_isn_t_available_on_this),
                    ),
                )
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
        homeConnect.applyRelayUrl(normalized)
        val current = configRepository.getConfig()
        reduce {
            state.copy(
                relayUrl = current.connectivity.relayUrl,
                settings = current.toHomeSettingsState(),
            )
        }
        discoverHosts(showErrors = false)
    }

    fun clearRelayUrl() = intent {
        homeConnect.clearRelay()
        val current = configRepository.getConfig()
        if (current.connectivity.relayUrl != null) return@intent
        relayPresence.clearPresence()
        reduce {
            state.copy(
                relayUrl = null,
                settings = current.toHomeSettingsState(),
                statusMessage = uiText(Res.string.msg_connection_server_removed_computers_on_your),
            )
        }
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_connection_server_removed)))
    }

    /** Saves a relay URL and completes host registration before onboarding advances. */
    suspend fun configureRelayForHost(url: String): Result<Unit> {
        val normalized = homeConnect.normalizeRelayUrl(url)
            ?: return Result.failure(IllegalArgumentException(uiText(Res.string.aui_relay_url_required).resolve()))
        return runCatching {
            homeConnect.applyRelayUrl(normalized)
            val current = configRepository.getConfig()
            intent {
                reduce {
                    state.copy(
                        relayUrl = current.connectivity.relayUrl,
                        settings = current.toHomeSettingsState(),
                    )
                }
            }
            relayPresence.ensureRegistered().getOrThrow()
            // The onboarding sheet shows the failure's message, so it carries resolved copy.
            val registered = configRepository.getConfig().connectivity
            if (registered.relayUrl != normalized || registered.relayDeviceId.isNullOrBlank()) {
                throw IllegalStateException(uiText(Res.string.msg_the_connection_server_didn_t_accept).resolve())
            }
        }
    }

    fun connectToRelayWithSupportCode(code: String, inlineFeedback: Boolean = true): Job {
        // A one-time code must not be consumed twice by a rapid Enter/click pair.
        if (closed || !supportCodeConnectGate.tryLock()) return scope.launch { }
        val request = intent {
            val trimmed = homeConnect.validateSupportCode(code)
            if (trimmed == null) {
                val message = uiText(Res.string.msg_enter_the_6_digit_support_code)
                reduce { state.copy(supportCodeError = message) }
                if (!inlineFeedback) postSideEffect(HomeSideEffect.ShowMessage(message))
                return@intent
            }
            val relayUrl = state.relayUrl ?: configRepository.getConfig().connectivity.relayUrl
            if (relayUrl.isNullOrBlank()) {
                val message = uiText(Res.string.msg_add_a_connection_server_in_settings)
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
                    uiText(Res.string.msg_couldn_t_reach_the_connection_server_2)
                } else {
                    uiText(Res.string.msg_that_code_didn_t_work_try)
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
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_renamed_to, computerDisplayName(trimmed))))
        discoverHosts(showErrors = false)
    }

    /** Add (or replace) a manual address-book entry from the Address Book screen. */
    fun addSavedHost(hostId: String, displayName: String, platform: Platform, notes: String, colorHex: String?) = intent {
        val trimmedId = hostId.trim()
        val trimmedName = displayName.trim().ifEmpty { trimmedId }
        if (trimmedId.isEmpty()) return@intent
        interactionLogger.action("screen.address_book", "address_book.add", mapOf("host_id" to trimmedId))
        val existing = state.addressBook.find { it.hostId == trimmedId }
        savedHostRepository.upsert(
            SavedHost(
                id = existing?.id ?: trimmedId,
                hostId = trimmedId,
                displayName = trimmedName,
                platform = platform,
                lastConnected = existing?.lastConnected,
                notes = notes.trim(),
                colorHex = colorHex,
                iconEmoji = existing?.iconEmoji,
            ),
        )
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, computerDisplayName(trimmedName))))
    }

    /**
     * Saved computers' Add: keep a computer the Add flow found (nearby, or just paired) in
     * the address book without connecting to it. Its notes, color and icon survive a re-add.
     */
    fun saveComputer(hostId: String) = intent {
        val host = (state.nearbyHosts + state.hosts + state.savedHosts).find { it.id == hostId } ?: hostRepository.getHost(hostId)
        host?.let { hostRepository.upsertHost(it) }
        upsertAddressBookEntry(hostId, host?.displayName?.takeIf { it.isNotBlank() } ?: hostId, host?.platform)
    }

    /** Saved computers' Add, from "ID or address": the address is kept as typed, not connected to. */
    fun saveAddress(address: String) = intent {
        val trimmed = homeConnect.validateManualAddress(address)
        if (trimmed == null) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_enter_an_ip_address_or_hostname)))
            return@intent
        }
        upsertAddressBookEntry(trimmed, computerDisplayName(trimmed), null)
    }

    /** Saved computers' Add, from a Lumina ID: its password is stored the way connecting stores it. */
    fun saveRelayDevice(deviceId: String, password: String) = intent {
        val trimmedId = homeConnect.validateRelayDeviceId(deviceId)
        val trimmedPassword = password.trim()
        if (trimmedId == null || trimmedPassword.isEmpty()) {
            val message = if (trimmedId == null) Res.string.msg_enter_a_9_digit_lumina_id else Res.string.msg_enter_the_device_password
            postSideEffect(HomeSideEffect.ShowMessage(uiText(message)))
            return@intent
        }
        val displayName = (state.hosts + state.savedHosts).find { it.id == trimmedId }?.displayName ?: trimmedId
        val hostId = saveRelayRoute(trimmedId, trimmedPassword, displayName) ?: return@intent
        upsertAddressBookEntry(hostId, displayName, null)
    }

    private suspend fun Syntax<HomeState, HomeSideEffect>.upsertAddressBookEntry(
        hostId: String,
        displayName: String,
        platform: Platform?,
    ) {
        interactionLogger.action("screen.address_book", "address_book.add", mapOf("host_id" to hostId))
        val existing = state.addressBook.find { it.hostId == hostId }
        val name = existing?.displayName?.takeIf { it.isNotBlank() && it != hostId } ?: displayName
        savedHostRepository.upsert(
            SavedHost(
                id = existing?.id ?: hostId,
                hostId = hostId,
                displayName = name,
                platform = platform ?: existing?.platform ?: Platform.WEB,
                lastConnected = existing?.lastConnected,
                notes = existing?.notes.orEmpty(),
                colorHex = existing?.colorHex,
                iconEmoji = existing?.iconEmoji,
            ),
        )
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, computerDisplayName(name))))
    }

    /** Edit an existing address-book entry (notes / color / display name / platform). */
    fun updateSavedHost(host: SavedHost) = intent {
        interactionLogger.action("screen.address_book", "address_book.update", mapOf("host_id" to host.hostId))
        savedHostRepository.upsert(host)
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_updated, computerDisplayName(host.displayName))))
    }

    fun removeFromAddressBook(id: String) = intent {
        interactionLogger.action("screen.address_book", "address_book.delete", mapOf("id" to id))
        savedHostRepository.delete(id)
        postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_removed_from_address_book)))
    }

    /** Connect straight from an address-book entry, refreshing [SavedHost.lastConnected]. */
    fun connectToSavedHost(host: SavedHost) = intent {
        connectToHost(
            host.hostId,
            displayNameOverride = host.displayName,
        )
    }

    suspend fun createHostSupportCode(): String? = homeConnect.createHostSupportCode()

    fun connectToRelayDevice(deviceId: String, password: String) = intent {
        val trimmedId = homeConnect.validateRelayDeviceId(deviceId)
        if (trimmedId == null) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_enter_a_9_digit_lumina_id)))
            return@intent
        }
        val trimmedPassword = password.trim()
        if (trimmedPassword.isEmpty()) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_enter_the_device_password)))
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
        val hostId = saveRelayRoute(trimmedId, trimmedPassword, displayName) ?: return@intent
        val freshSettings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = freshSettings,
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(hostId))
    }

    private suspend fun Syntax<HomeState, HomeSideEffect>.saveRelayRoute(deviceId: String, password: String, name: String): String? =
        try {
            homeConnect.saveRelayComputer(deviceId, password, name)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            postSideEffect(HomeSideEffect.ShowMessage(error.message?.let(::verbatim) ?: uiText(Res.string.msg_add_a_connection_server_in_settings)))
            null
        }

    fun cancelSessionLaunch() = intent {
        reduce { state.copy(connectionStatus = ConnectionStatus.DISCONNECTED) }
    }

    fun connectToAddress(address: String) = intent {
        val trimmed = homeConnect.validateManualAddress(address)
        if (trimmed == null) {
            postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_enter_an_ip_address_or_hostname)))
            return@intent
        }
        interactionLogger.action("screen.home", "host.connect_manual", mapOf("address" to trimmed))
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

    fun reloadSavedMachines() = scope.launch { machines.loadAllMachines() }

    suspend fun saveVncMachine(machine: VncMachine) = machines.saveVncMachine(machine)

    fun deleteVncMachine(machine: VncMachine) = machines.deleteVncMachine(machine)

    fun connectToVncMachine(machine: VncMachine) = intent {
        interactionLogger.action(
            "screen.home",
            "vnc.connect",
            mapOf("host_id" to machine.hostEndpointId(), "name" to machine.name),
        )
        val freshSettings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = freshSettings,
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(machine.id))
    }

    suspend fun saveRdpMachine(machine: RdpMachine, password: String? = null) = machines.saveRdpMachine(machine, password)

    fun saveGliffComputer(gliff: com.lumina.domain.model.GliffProfile, password: String, connect: Boolean) = intent {
        try {
            val id = homeConnect.saveGliffComputer(gliff, password)
            if (connect) {
                reduce { state.copy(connectionStatus = ConnectionStatus.CONNECTING) }
                postSideEffect(HomeSideEffect.NavigateToSession(id))
            } else {
                discoverHosts(showErrors = false)
                postSideEffect(HomeSideEffect.ShowMessage(uiText(Res.string.msg_saved, gliff.host)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            postSideEffect(
                HomeSideEffect.ShowMessage(
                    error.message?.let(::verbatim) ?: uiText(Res.string.msg_something_went_wrong_try_again),
                ),
            )
        }
    }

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
        val freshSettings = configRepository.getConfig().toHomeSettingsState()
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = freshSettings,
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(machine.id))
    }

    fun connectToHost(hostId: String, companionMode: Boolean = false, displayNameOverride: String? = null) = intent {
        val host = (state.hosts + state.savedHosts).find { it.id == hostId } ?: hostRepository.getHost(hostId)
        val displayName = displayNameOverride?.takeIf { it.isNotBlank() } ?: host?.displayName ?: hostId
        interactionLogger.setSessionContext(hostId = hostId)
        interactionLogger.action("screen.home", "host.connect", mapOf("host_id" to hostId, "host_name" to displayName))
        homeConnect.prepareHostConnect(host)
        // Auto-save: every connect adds/refreshes the host in the address book, preserving any
        // user-edited notes / color / icon. Successful connection records history separately.
        val existingEntry = state.addressBook.find { it.hostId == hostId }
        savedHostRepository.upsert(
            SavedHost(
                id = existingEntry?.id ?: hostId,
                hostId = hostId,
                displayName = displayName,
                platform = host?.platform ?: existingEntry?.platform ?: Platform.WEB,
                lastConnected = existingEntry?.lastConnected,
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
        val label = hostName?.takeIf { it.isNotBlank() } ?: uiText(Res.string.msg_your_computer)
        reduce {
            state.copy(
                isAutoConnecting = true,
                connectionStatus = ConnectionStatus.CONNECTING,
                statusMessage = uiText(Res.string.msg_opening, label),
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(hostId))
        reduce { state.copy(isAutoConnecting = false) }
    }

    // ── Sharing and pairing ─────────────────────────────────────────────────────
    suspend fun rotateHostPassword(): String? = sharingActions.rotateHostPassword()

    fun openInvitationDialog() = sharingActions.openInvitationDialog()

    fun closeInvitationDialog() = sharingActions.closeInvitationDialog()

    fun consumeInvitationDeepLink(raw: String) = sharingActions.consumeInvitationDeepLink(raw)

    fun acceptPendingInvitation() = sharingActions.acceptPendingInvitation()

    fun clearPendingInvitation() = sharingActions.clearPendingInvitation()

    fun previewPairing(raw: String, saveOnly: Boolean = false) = sharingActions.previewPairing(raw, saveOnly)

    fun confirmPairing(requestId: Long) = sharingActions.confirmPairing(requestId)

    fun dismissPairing(requestId: Long?) = sharingActions.dismissPairing(requestId)

    // ── Settings ────────────────────────────────────────────────────────────────
    fun openSettings() = settingsActions.openSettings()

    fun closeSettings() = settingsActions.closeSettings()

    fun completeOnboarding() = settingsActions.completeOnboarding()

    fun exportSettingsYaml() = settingsActions.exportSettingsYaml()

    fun setAutoFindDevices(enabled: Boolean) = settingsActions.setAutoFindDevices(enabled)

    fun setTailscaleEnabled(enabled: Boolean) = settingsActions.setTailscaleEnabled(enabled)

    fun setStreamQualityPreset(preset: StreamQualityPreset) = settingsActions.setStreamQualityPreset(preset)

    fun setRequirePin(enabled: Boolean) = settingsActions.setRequirePin(enabled)

    fun setTransportPreference(preference: TransportPreference) = settingsActions.setTransportPreference(preference)

    fun removeTrustedHost(hostId: String) = settingsActions.removeTrustedHost(hostId)

    fun trustHost(hostId: String) = settingsActions.trustHost(hostId)

    fun showCopiedMessage(message: UiText) = settingsActions.showCopiedMessage(message)

    fun setAppPin(pin: String) = settingsActions.setAppPin(pin)

    fun setAllowCidrList(value: String) = settingsActions.setAllowCidrList(value)

    fun setHighQualityColor(enabled: Boolean) = settingsActions.setHighQualityColor(enabled)

    fun setSmoothScaling(enabled: Boolean) = settingsActions.setSmoothScaling(enabled)

    fun updateSetting(persist: (LuminaConfig) -> LuminaConfig) = settingsActions.updateSetting(persist)

    /** Ensures relay registration and heartbeat before starting desktop host sharing. */
    suspend fun ensureHostReady(): Result<Unit> = relayPresence.ensureRegistered()

    /** Relay device online status, owned by the process-wide [RelayDevicePresence] singleton. */
    val hostStatuses: StateFlow<Map<String, Boolean>> get() = relayPresence.hostStatuses

    /** Authenticated relay reachability, including last-seen metadata. */
    val hostReachability: StateFlow<Map<String, HostOnlineStatus>> get() = relayPresence.hostReachability

}
