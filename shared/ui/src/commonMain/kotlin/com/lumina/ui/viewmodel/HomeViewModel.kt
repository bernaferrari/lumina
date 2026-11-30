package com.lumina.ui.viewmodel

import com.lumina.connectivity.ConnectionMode
import com.lumina.connectivity.relay.syncRelayBootstrap
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.HostOnlineStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.SavedHost
import com.lumina.domain.model.StreamQualityPreset
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.VncMachine
import com.lumina.ui.relay.RelayDevicePresence
import com.lumina.ui.relay.relayStatusRoutes
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_find_computers_try_again
import com.lumina.ui.res.msg_couldn_t_load_saved_connection_preferences
import com.lumina.ui.res.msg_couldn_t_reach_the_connection_server
import com.lumina.ui.res.msg_find_your_computers_and_phones_on
import com.lumina.ui.res.msg_looking_for_your_computers
import com.lumina.ui.res.msg_nearby_search_is_unavailable_try_again
import com.lumina.ui.res.msg_nothing_found_yet_open_lumina_on
import com.lumina.ui.res.msg_opening
import com.lumina.ui.res.msg_something_went_wrong_try_again
import com.lumina.ui.res.msg_tailscale_is_on_you_can_connect
import com.lumina.ui.res.msg_tailscale_is_ready
import com.lumina.ui.res.msg_tailscale_isn_t_available_on_this
import com.lumina.ui.res.msg_welcome_back_continue_with_or_find
import com.lumina.ui.res.msg_your_computer
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.home.HomeConnectCoordinator
import com.lumina.ui.viewmodel.home.HomeDiscoveryDeps
import com.lumina.ui.viewmodel.home.HomeMachinesCoordinator
import com.lumina.ui.viewmodel.home.HomeRelayActions
import com.lumina.ui.viewmodel.home.HomeRelayDeps
import com.lumina.ui.viewmodel.home.HomeSavedHostActions
import com.lumina.ui.viewmodel.home.HomeSettingsActions
import com.lumina.ui.viewmodel.home.HomeSettingsDeps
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
    private val discovery: HomeDiscoveryDeps,
    private val relay: HomeRelayDeps,
    private val settings: HomeSettingsDeps,
    private val homeConnect: HomeConnectCoordinator,
    @Named("main") parentScope: CoroutineScope,
) : OrbitContainerHost<HomeState, HomeState, HomeSideEffect> {
    private val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)
    override val container: OrbitContainer<HomeState, HomeState, HomeSideEffect> =
        scope.orbitContainer(HomeState())

    private var autoConnectAttempted = false
    private var closed = false

    /** Machine CRUD and saved-host removal, mirroring the session-side controllers. */
    private val machines =
        HomeMachinesCoordinator(
            host = this,
            homeConnect = homeConnect,
            sessionRepository = discovery.sessionRepository,
            rdpMachineStore = discovery.rdpMachineStore,
            rediscoverHosts = { discoverHosts(showErrors = false) },
        )

    /** Settings pages' actions. */
    private val settingsActions =
        HomeSettingsActions(
            host = this,
            deps = settings,
            discoverHosts = { showErrors -> discoverHosts(showErrors = showErrors) },
            enableTailscale = { enableTailscale() },
        )

    /** Relay URL, support-code, and relay-device actions. */
    private val relayActions =
        HomeRelayActions(
            container = this,
            relay = relay,
            settings = settings,
            homeConnect = homeConnect,
            discoverHosts = { showErrors -> discoverHosts(showErrors = showErrors) },
            scope = scope,
            isClosed = { closed },
            launchSession = { hostId -> launchSession(hostId) },
        )

    /** Saved computers, manual addresses, and legacy machine actions. */
    private val savedHostActions =
        HomeSavedHostActions(
            container = this,
            discovery = discovery,
            settings = settings,
            homeConnect = homeConnect,
            machines = machines,
            discoverHosts = { showErrors -> discoverHosts(showErrors = showErrors) },
            connectToHost = { hostId, displayNameOverride -> connectToHost(hostId, displayNameOverride = displayNameOverride) },
            launchSession = { hostId -> launchSession(hostId) },
            saveRelayRoute = { deviceId, password, name ->
                with(relayActions) { saveRelayRoute(deviceId, password, name) }
            },
        )

    /** Invitation links, pairing imports and relay password rotation. */
    private val sharingActions =
        HomeSharingActions(
            host = this,
            configRepository = settings.configRepository,
            homeConnect = homeConnect,
            relay = relay,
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
                val overrides = discovery.sessionRepository.getProfiles().distinctBy { it.hostId }.mapNotNull { profile ->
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
            discovery.hostRepository.observeHosts().collectLatest { hosts ->
                intent {
                    reduce { state.withDiscoveredHosts(hosts) }
                }
            }
        }
        scope.launch {
            discovery.savedHostRepository.observeSavedHosts().collectLatest { book ->
                intent { reduce { state.copy(addressBook = book) } }
            }
        }
        scope.launch {
            settings.configRepository.observeConfig().collect { config ->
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
            settings.configRepository.observeConfig().collect {
                relay.relayPresence.ensureRegistered()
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
                (
                    current.savedHosts.asSequence().map { it.id } +
                        current.hosts.asSequence().map { it.id } +
                        current.addressBook.asSequence().map { it.hostId }
                    ).toSet()
            }.distinctUntilChanged()
            combine(settings.configRepository.observeConfig(), inventory) { config, ids -> config to relayStatusRoutes(config, ids) }
                .collect { (config, routes) -> relay.relayPresence.updateHostStatusPolling(config, routes) }
        }
        scope.launch {
            discovery.connectivity.observeConnectionState().collect { connection ->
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
            val config = settings.configRepository.getConfig()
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
        settings.interactionLogger.action("screen.home", "hosts.discover")
        reduce {
            state.copy(isDiscovering = true, discoveryError = null, statusMessage = uiText(Res.string.msg_looking_for_your_computers))
        }
        try {
            state.relayUrl?.takeUnless { localOnly }?.let { url ->
                suspendRunCatching { syncRelayBootstrap(url, relay.relayBootstrapClient, settings.configRepository) }
            }
            val hosts = discovery.connectivity.discoverHosts(forceLocalDiscovery = showErrors || localOnly, localOnly = localOnly)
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
        discovery.connectivity
            .enableTailscale()
            .onSuccess {
                val config = settings.homeSettings.update { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = true)) }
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
                val config = settings.homeSettings.update { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = false)) }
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
        settings.interactionLogger.lifecycle("returned_from_session")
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

    fun configureRelayUrl(url: String) = relayActions.configureRelayUrl(url)

    fun clearRelayUrl() = relayActions.clearRelayUrl()

    suspend fun configureRelayForHost(url: String): Result<Unit> = relayActions.configureRelayForHost(url)

    fun connectToRelayWithSupportCode(code: String, inlineFeedback: Boolean = true): Job =
        relayActions.connectToRelayWithSupportCode(code, inlineFeedback)

    fun clearSupportCodeFeedback() = relayActions.clearSupportCodeFeedback()

    fun setSavedHostTransport(hostId: String, preference: TransportPreference) = savedHostActions.setSavedHostTransport(hostId, preference)

    fun renameSavedHost(hostId: String, displayName: String) = savedHostActions.renameSavedHost(hostId, displayName)

    fun addSavedHost(hostId: String, displayName: String, platform: Platform, notes: String, colorHex: String?) =
        savedHostActions.addSavedHost(hostId, displayName, platform, notes, colorHex)

    fun saveComputer(hostId: String) = savedHostActions.saveComputer(hostId)

    fun saveAddress(address: String) = savedHostActions.saveAddress(address)

    fun saveRelayDevice(deviceId: String, password: String) = savedHostActions.saveRelayDevice(deviceId, password)

    fun updateSavedHost(host: SavedHost) = savedHostActions.updateSavedHost(host)

    fun removeFromAddressBook(id: String) = savedHostActions.removeFromAddressBook(id)

    fun connectToSavedHost(host: SavedHost) = savedHostActions.connectToSavedHost(host)

    fun connectToRelayDevice(deviceId: String, password: String) = relayActions.connectToRelayDevice(deviceId, password)

    fun connectToAddress(address: String) = savedHostActions.connectToAddress(address)

    fun connectToVncMachine(machine: VncMachine) = savedHostActions.connectToVncMachine(machine)

    fun saveGliffComputer(gliff: com.lumina.domain.model.GliffProfile, password: String, connect: Boolean) =
        savedHostActions.saveGliffComputer(gliff, password, connect)

    fun wakeVncMachine(machine: VncMachine) = savedHostActions.wakeVncMachine(machine)

    fun wakeRdpMachine(machine: RdpMachine) = savedHostActions.wakeRdpMachine(machine)

    fun connectToRdpMachine(machine: RdpMachine) = savedHostActions.connectToRdpMachine(machine)

    fun removeSavedHost(hostId: String) = machines.removeSavedHost(hostId)

    suspend fun createHostSupportCode(): String? = homeConnect.createHostSupportCode()

    fun cancelSessionLaunch() = intent {
        reduce { state.copy(connectionStatus = ConnectionStatus.DISCONNECTED) }
    }

    /** Relay readiness copy for host/onboarding surfaces (Settings, share sheet). */
    suspend fun relayOnboardingStatus() = homeConnect.relayOnboardingHint(settings.configRepository.getConfig())

    fun reloadSavedMachines() = scope.launch { machines.loadAllMachines() }

    suspend fun saveVncMachine(machine: VncMachine) = machines.saveVncMachine(machine)

    fun deleteVncMachine(machine: VncMachine) = machines.deleteVncMachine(machine)

    suspend fun saveRdpMachine(machine: RdpMachine, password: String? = null) = machines.saveRdpMachine(machine, password)

    fun deleteRdpMachine(machine: RdpMachine) = machines.deleteRdpMachine(machine)

    fun connectToHost(hostId: String, companionMode: Boolean = false, displayNameOverride: String? = null) = intent {
        val host = (state.hosts + state.savedHosts).find { it.id == hostId } ?: discovery.hostRepository.getHost(hostId)
        val displayName = displayNameOverride?.takeIf { it.isNotBlank() } ?: host?.displayName ?: hostId
        settings.interactionLogger.setSessionContext(hostId = hostId)
        settings.interactionLogger.action("screen.home", "host.connect", mapOf("host_id" to hostId, "host_name" to displayName))
        homeConnect.prepareHostConnect(host)
        // Auto-save: every connect adds/refreshes the host in the address book, preserving any
        // user-edited notes / color / icon. Successful connection records history separately.
        val existingEntry = state.addressBook.find { it.hostId == hostId }
        discovery.savedHostRepository.upsert(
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
        launchSession(hostId, companionMode)
    }

    private suspend fun Syntax<HomeState, HomeSideEffect>.launchSession(hostId: String, companionMode: Boolean = false) {
        val freshSettings = settings.configRepository.getConfig().toHomeSettingsState()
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
    suspend fun ensureHostReady(): Result<Unit> = relay.relayPresence.ensureRegistered()

    /** Relay device online status, owned by the process-wide [RelayDevicePresence] singleton. */
    val hostStatuses: StateFlow<Map<String, Boolean>> get() = relay.relayPresence.hostStatuses

    /** Authenticated relay reachability, including last-seen metadata. */
    val hostReachability: StateFlow<Map<String, HostOnlineStatus>> get() = relay.relayPresence.hostReachability
}
