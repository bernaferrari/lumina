package com.luminaflex.ui.viewmodel
import com.luminaflex.domain.model.isImplemented

import com.luminaflex.connectivity.ConnectivityManager
import com.luminaflex.connectivity.rdp.RdpMachineStore
import com.luminaflex.connectivity.rdp.toRdpMachine
import com.luminaflex.connectivity.vnc.VncMachineStore
import com.luminaflex.connectivity.vnc.toVncMachine
import com.luminaflex.connectivity.vnc.connectionProfileForHost
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.SessionInvitation
import com.luminaflex.domain.model.VncMachine
import com.luminaflex.domain.usecase.GenerateInvitationUseCase
import com.luminaflex.domain.security.CredentialVault
import com.luminaflex.domain.repository.SessionRepository
import com.luminaflex.connectivity.ConnectionMode
import com.luminaflex.connectivity.relay.RelayBootstrapClient
import com.luminaflex.connectivity.relay.RelayDeviceRegistry
import com.luminaflex.connectivity.relay.syncRelayBootstrap
import com.luminaflex.connectivity.relay.isRelayDeviceId
import com.luminaflex.ui.relay.RelayHostSessionWatcher
import com.luminaflex.domain.model.HostPowerAction
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.security.PinHasher
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.SavedHost
import com.luminaflex.domain.model.FrameRateOption
import com.luminaflex.domain.model.CodecPreference
import com.luminaflex.domain.model.FrameRateCap
import com.luminaflex.domain.model.ResolutionCap
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.domain.model.StreamQualityPreset
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.userLabel
import com.luminaflex.domain.model.toTransportType
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.domain.repository.SavedHostRepository
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.ui.preview.HostPreviewStore
import com.luminaflex.network.WakeOnLan
import com.luminaflex.ui.platform.interactionLogPlatformId
import com.luminaflex.ui.platform.readHostCertBase64
import com.luminaflex.ui.platform.supportsHostMode
import com.luminaflex.ui.viewmodel.home.HomeConnectCoordinator
import com.luminaflex.ui.viewmodel.home.HomeSettingsCoordinator
import com.luminaflex.engine.host.HostStatusChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Clock
import org.orbitmvi.orbit.Container
import org.orbitmvi.orbit.ContainerHost
import org.koin.core.annotation.Factory
import org.koin.core.annotation.Named
import org.orbitmvi.orbit.container

data class HomeSettingsState(
    val autoFindDevices: Boolean = true,
    val autoConnectEnabled: Boolean = false,
    val lastConnectedHostName: String? = null,
    val tailscaleEnabled: Boolean = false,
    val phoneViewportDefault: Boolean = false,
    val hostLiveNotification: Boolean = true,
    val theme: String = "system",
    val streamQualityPreset: StreamQualityPreset = StreamQualityPreset.AUTO,
    val highQualityColor: Boolean = false,
    val smoothScaling: Boolean = true,
    val streamQualitySummary: String = "Smart · 1080p",
    val frameRateLock: Boolean = true,
    val targetFps: Int = 60,
    val requirePin: Boolean = false,
    val hasPinSet: Boolean = false,
    val biometricUnlock: Boolean = true,
    val auditLogging: Boolean = false,
    val developerMode: Boolean = false,
    val hotCorners: Boolean = true,
    val onDisconnectAction: HostPowerAction = HostPowerAction.LOCK,
    val trustedHosts: List<String> = emptyList(),
    val lastConnectedHostId: String? = null,
    val menuBarIconEnabled: Boolean = true,
    val hideDockWhenBackgrounded: Boolean = false,
    val turnUrl: String = "",
    val turnUsername: String = "",
    val turnCredential: String = "",
    val collaboration: Boolean = false,
    val aiAssist: Boolean = false,
    val printing: Boolean = false,
    val relayUrl: String = "",
    /** Actionable relay readiness line for Settings / host share UX. */
    val relayOnboardingHint: String = "",
    val autoReconnectSessions: Boolean = true,
    val transportPreference: TransportPreference = TransportPreference.AUTO,
    val codecPreference: CodecPreference = CodecPreference.AUTO,
    val resolutionCap: ResolutionCap = ResolutionCap.NATIVE,
    val frameRateCap: FrameRateCap = FrameRateCap.FPS_60,
    /** Comma-separated CIDR ranges for the IP-allowlist text field (e.g. "192.168.1.0/24, 10.0.0.0/8"). */
    val allowCidrList: String = "",
    /** Hard cap on a single session's duration in minutes; 0 = unlimited. */
    val maxSessionMinutes: Int = 0,
    /** Auto-disconnect after this many idle minutes; 0 = unlimited. */
    val idleTimeoutMinutes: Int = 0,
    /** First-run wizard dismissed; suppresses the onboarding overlay. */
    val onboardingCompleted: Boolean = false,
)

data class HomeState(
    val hosts: List<RemoteHost> = emptyList(),
    val savedHosts: List<RemoteHost> = emptyList(),
    val nearbyHosts: List<RemoteHost> = emptyList(),
    val addressBook: List<SavedHost> = emptyList(),
    val isDiscovering: Boolean = false,
    val connectionStatus: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val connectionMode: ConnectionMode = ConnectionMode.IDLE,
    val tailscaleActive: Boolean = false,
    val error: String? = null,
    val settingsVisible: Boolean = false,
    val settings: HomeSettingsState = HomeSettingsState(),
    val statusMessage: String = "Find your computers and phones on this network.",
    val isAutoConnecting: Boolean = false,
    val relayUrl: String? = null,
    val relayDeviceId: String? = null,
    val relayDevicePassword: String? = null,
    val relayDeviceName: String? = null,
    val isRegisteringRelayDevice: Boolean = false,
    /** Parsed from an inbound `lumina://connect` / web invitation link; pre-fills the connect form. */
    val pendingInvitation: SessionInvitation? = null,
    /** Share-this-computer invitation dialog: the generated deep link (null while loading/error). */
    val invitationDialogVisible: Boolean = false,
    val invitationUrl: String? = null,
    val invitationWebUrl: String? = null,
    val isGeneratingInvitation: Boolean = false,
    val vncMachines: List<VncMachine> = emptyList(),
    val addVncMachineSheetVisible: Boolean = false,
    val rdpMachines: List<RdpMachine> = emptyList(),
    val addRdpMachineSheetVisible: Boolean = false,
    /** True once the persisted config has been applied; gates first-run UI that would otherwise flash before hydration. */
    val configHydrated: Boolean = false,
)

sealed interface HomeSideEffect {
    data class NavigateToSession(val hostId: String) : HomeSideEffect
    data class ShowMessage(val message: String) : HomeSideEffect
    data class CopyConfigYaml(val yaml: String) : HomeSideEffect
}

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
    private val relayHostSessionWatcher: RelayHostSessionWatcher,
    private val hostPreviewStore: HostPreviewStore,
    private val interactionLogger: InteractionLogger,
    private val sessionRepository: SessionRepository,
    private val vncMachineStore: VncMachineStore,
    private val rdpMachineStore: RdpMachineStore,
    private val credentialVault: CredentialVault,
    @Named("main") private val scope: CoroutineScope,
) : ContainerHost<HomeState, HomeSideEffect> {

    override val container: Container<HomeState, HomeSideEffect> =
        scope.container(HomeState())

    private var autoConnectAttempted = false
    private var relayHeartbeatJob: Job? = null
    private var hostStatusJob: Job? = null
    private var hostStatusCreds: RelayStatusCreds? = null

    private val _hostStatuses = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    /** Relay-derived online state keyed by host id (only relay device ids are polled). */
    val hostStatuses: StateFlow<Map<String, Boolean>> = _hostStatuses.asStateFlow()

    init {
        scope.launch {
            refreshVncMachines()
            refreshRdpMachines()
        }
        scope.launch {
            hostRepository.observeHosts().collectLatest { hosts ->
                val nearby = hosts.filter { it.online }
                val saved = hosts
                    .filter { !it.online }
                    .sortedByDescending { it.lastSeen.orEmpty() }
                intent {
                    reduce {
                        state.copy(
                            hosts = nearby,
                            nearbyHosts = nearby,
                            savedHosts = saved,
                        )
                    }
                }
            }
        }
        scope.launch {
            savedHostRepository.observeSavedHosts().collectLatest { book ->
                intent { reduce { state.copy(addressBook = book) } }
            }
        }
        scope.launch {
            configRepository.observeConfig().collectLatest { config ->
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
                ensureRelayDeviceRegistered(config)
                startHostStatusPolling(config)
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
                    val welcome = settings.lastConnectedHostName?.let { name ->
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
                try {
                    connectivity.discoverHosts()
                } catch (_: Exception) {
                    // Registry may still resolve via Tailscale or saved endpoints.
                }
                attemptAutoConnect(lastHostId, config.viewer.lastConnectedHostName)
                return@launch
            }

            if (config.connectivity.mdnsDiscovery) {
                discoverHosts(showErrors = false)
            }
        }
    }

    fun discoverHosts(showErrors: Boolean = true) = intent {
        interactionLogger.action("screen.home", "hosts.discover")
        reduce { state.copy(isDiscovering = true, error = null, statusMessage = "Looking for your computers…") }
        try {
            state.relayUrl?.let { url ->
                runCatching { syncRelayBootstrap(url, relayBootstrapClient, configRepository) }
            }
            val hosts = connectivity.discoverHosts()
            hostPreviewStore.warmCache(hosts.map { it.id })
            val message = when {
                hosts.isEmpty() -> "Nothing found yet. Open Lumina on the device you want, then try again."
                hosts.size == 1 -> "1 device ready — tap Open."
                else -> "${hosts.size} devices ready — tap one to open."
            }
            reduce {
                state.copy(
                    hosts = hosts,
                    isDiscovering = false,
                    statusMessage = message,
                )
            }
        } catch (e: Exception) {
            reduce {
                state.copy(
                    isDiscovering = false,
                    error = e.message,
                    statusMessage = "Couldn't find devices. Try again in a moment.",
                )
            }
            if (showErrors) {
                postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Something went wrong. Try again."))
            }
        }
    }

    fun enableTailscale() = intent {
        connectivity.enableTailscale()
            .onSuccess {
                val hosts = connectivity.discoverHosts()
                hostPreviewStore.warmCache(hosts.map { it.id })
                reduce {
                    state.copy(
                        hosts = hosts,
                        tailscaleActive = true,
                        statusMessage = "Tailscale is on — you can connect from anywhere.",
                    )
                }
                postSideEffect(HomeSideEffect.ShowMessage("Tailscale is ready."))
            }
            .onFailure { error ->
                postSideEffect(HomeSideEffect.ShowMessage(error.message ?: "Tailscale isn't available on this device."))
            }
    }

    fun clearError() = intent {
        reduce { state.copy(error = null) }
    }

    fun onReturnedFromSession() = intent {
        interactionLogger.lifecycle("returned_from_session")
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                isAutoConnecting = false,
            )
        }
        if (state.settings.autoFindDevices && state.hosts.isEmpty()) {
            discoverHosts(showErrors = false)
        }
    }


    fun configureRelayUrl(url: String) = intent {
        val normalized = homeConnect.normalizeRelayUrl(url) ?: return@intent
        val applied = homeConnect.applyRelayUrl(normalized)
        reduce {
            state.copy(
                relayUrl = applied,
                error = null,
                settings = state.settings.copy(relayUrl = applied),
            )
        }
        discoverHosts(showErrors = false)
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
        try {
            val conn = homeConnect.connectWithSupportCode(relayUrl, trimmed)
            postSideEffect(HomeSideEffect.NavigateToSession(conn.deviceId))
        } catch (e: Exception) {
            postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Invalid or expired code"))
        }
    }

    fun removeSavedHost(hostId: String) = intent {
        homeConnect.removeSavedHost(hostId)
        postSideEffect(HomeSideEffect.ShowMessage("Removed from My computers"))
        discoverHosts(showErrors = false)
    }

    fun setSavedHostTransport(hostId: String, preference: TransportPreference) = intent {
        val host = hostRepository.getHost(hostId)
            ?: state.savedHosts.find { it.id == hostId }
            ?: state.hosts.find { it.id == hostId }
        val displayName = host?.displayName ?: hostId
        homeConnect.setSavedHostTransport(hostId, preference, displayName)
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
    fun addSavedHost(
        hostId: String,
        displayName: String,
        platform: Platform,
        notes: String,
        colorHex: String?,
    ) = intent {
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
        postSideEffect(HomeSideEffect.ShowMessage("Saved ${trimmedName}"))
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
        val now = Clock.System.now().toString()
        savedHostRepository.upsert(host.copy(lastConnected = now))
        interactionLogger.setSessionContext(hostId = host.hostId)
        interactionLogger.action(
            "screen.address_book",
            "address_book.connect",
            mapOf("host_id" to host.hostId, "host_name" to host.displayName),
        )
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = state.settings.copy(lastConnectedHostName = host.displayName),
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(host.hostId))
    }

    suspend fun createHostSupportCode(): String? = homeConnect.createHostSupportCode()

    /**
     * Rotates this device's relay password via `?rotate_password=true`, persists
     * the new credential, and surfaces it once. Returns the new plaintext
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
            val newPassword = relayDeviceRegistry.rotatePassword(relayUrl, deviceId, password)
            configRepository.updateConfig { current ->
                current.copy(
                    connectivity = current.connectivity.copy(relayDevicePassword = newPassword),
                )
            }
            intent { reduce { state.copy(relayDevicePassword = newPassword) } }
            newPassword
        } catch (e: Exception) {
            intent { postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Couldn't rotate password.")) }
            null
        }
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
        val displayName = state.hosts.find { it.id == trimmedId }?.displayName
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
    suspend fun relayOnboardingStatus() =
        homeConnect.relayOnboardingHint(configRepository.getConfig())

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
        val machines = sessionRepository.getProfiles()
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

    fun connectToHost(hostId: String) = intent {
        val host = state.hosts.find { it.id == hostId }
        val displayName = host?.displayName ?: hostId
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
        postSideEffect(HomeSideEffect.NavigateToSession(hostId))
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
     * [com.luminaflex.domain.model.AppSettings.onboardingCompleted]. Called both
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
        homeSettings.setTailscaleEnabled(enabled)
        reduce { state.copy(settings = state.settings.copy(tailscaleEnabled = enabled)) }
        if (enabled) enableTailscale()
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

    fun setStreamQualityPreset(preset: StreamQualityPreset) = intent {
        val enableColor = preset == StreamQualityPreset.WIDE_P3 || state.settings.highQualityColor
        val profile = StreamQualityProfiles.resolve(
            configRepository.getConfig().streaming.copy(
                qualityPreset = preset,
                wideColorEnabled = enableColor,
            ),
        )
        updateConfig { config ->
            config.copy(
                streaming = config.streaming.copy(
                    qualityPreset = preset,
                    wideColorEnabled = enableColor,
                ),
            )
        }
        reduce {
            state.copy(
                settings = state.settings.copy(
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
                security = config.security.copy(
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
                security = config.security.copy(
                    trustedHosts = config.security.trustedHosts.filterNot {
                        it.equals(hostId, ignoreCase = true)
                    },
                ),
            )
        }
        reduce {
            state.copy(
                settings = state.settings.copy(
                    trustedHosts = state.settings.trustedHosts.filterNot {
                        it.equals(hostId, ignoreCase = true)
                    },
                ),
            )
        }
    }

    fun trustLastConnectedHost() = intent {
        val hostId = state.settings.lastConnectedHostId?.trim().orEmpty()
        if (hostId.isBlank()) {
            postSideEffect(HomeSideEffect.ShowMessage("Connect to a device first, then add it here."))
            return@intent
        }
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
        postSideEffect(HomeSideEffect.ShowMessage("Added \"$hostId\" to trusted devices."))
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
        postSideEffect(HomeSideEffect.ShowMessage("PIN saved. LuminaFlex will lock on next launch."))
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
                streaming = config.streaming.copy(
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
        val profile = StreamQualityProfiles.resolve(
            config.streaming.copy(wideColorEnabled = enabled),
        )
        updateConfig { current ->
            current.copy(streaming = current.streaming.copy(wideColorEnabled = enabled))
        }
        reduce {
            state.copy(
                settings = state.settings.copy(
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
    suspend fun ensureHostReady() {
        ensureRelayDeviceRegistered(configRepository.getConfig())
    }

    private suspend fun ensureRelayDeviceRegistered(config: LuminaConfig) {
        if (!supportsHostMode) {
            relayHeartbeatJob?.cancel()
            relayHeartbeatJob = null
            relayHostSessionWatcher.stop()
            return
        }

        val relayUrl = config.connectivity.relayUrl?.trim()?.takeIf { it.isNotEmpty() } ?: run {
            relayHeartbeatJob?.cancel()
            relayHeartbeatJob = null
            relayHostSessionWatcher.stop()
            return
        }

        val existingId = config.connectivity.relayDeviceId
        val existingToken = config.connectivity.relayDeviceToken
        val hostCertB64 = readHostCertBase64(config.viewer.hostCertPath)

        if (!existingId.isNullOrBlank() && !existingToken.isNullOrBlank()) {
            if (hostCertB64 != null) {
                runCatching {
                    relayDeviceRegistry.registerDevice(
                        relayUrl = relayUrl,
                        name = config.connectivity.relayDeviceName ?: "Lumina device",
                        platform = interactionLogPlatformId,
                        deviceId = existingId,
                        hostCertB64 = hostCertB64,
                    )
                }
            }
            startRelayHeartbeat(relayUrl, existingId, existingToken)
            return
        }

        intent { reduce { state.copy(isRegisteringRelayDevice = true) } }
        try {
            val registration = relayDeviceRegistry.registerDevice(
                relayUrl = relayUrl,
                name = config.connectivity.relayDeviceName ?: "Lumina device",
                platform = interactionLogPlatformId,
                deviceId = existingId,
                hostCertB64 = hostCertB64,
            )
            configRepository.updateConfig { current ->
                current.copy(
                    connectivity = current.connectivity.copy(
                        relayDeviceId = registration.deviceId,
                        relayDevicePassword = registration.password.takeIf { it.isNotBlank() }
                            ?: current.connectivity.relayDevicePassword,
                        relayDeviceToken = registration.token,
                        relayDeviceName = registration.name,
                    ),
                )
            }
            if (config.connectivity.pinMyComputerOnRelay) {
                runCatching {
                    relayDeviceRegistry.setDevicePinned(
                        relayUrl,
                        registration.deviceId,
                        registration.token,
                        pinned = true,
                    )
                }
            }
            startRelayHeartbeat(relayUrl, registration.deviceId, registration.token)
        } catch (e: Exception) {
            intent {
                reduce { state.copy(error = e.message) }
                postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Couldn't register with relay."))
            }
        } finally {
            intent { reduce { state.copy(isRegisteringRelayDevice = false) } }
        }
    }

    private fun startRelayHeartbeat(relayUrl: String, deviceId: String, token: String) {
        if (token.isBlank()) return
        relayHeartbeatJob?.cancel()
        relayHostSessionWatcher.start(scope)
        relayHeartbeatJob = scope.launch {
            while (isActive) {
                runCatching {
                    relayDeviceRegistry.heartbeat(relayUrl, deviceId, token)
                }
                delay(30_000)
            }
        }
    }

    /**
     * Starts (or restarts) a background poll that refreshes [hostStatuses] from the
     * relay every [HOST_STATUS_POLL_MS]. Independent of host mode — a viewer that is
     * registered with the relay (own device id + token) can still check whether its
     * saved hosts are online. When the relay is unconfigured the poll stops and the
     * status map is cleared so stale dots don't linger.
     */
    private fun startHostStatusPolling(config: LuminaConfig) {
        val relayUrl = config.connectivity.relayUrl?.trim()?.takeIf { it.isNotEmpty() }
        val deviceId = config.connectivity.relayDeviceId?.trim()?.takeIf { it.isNotEmpty() }
        val token = config.connectivity.relayDeviceToken?.trim()?.takeIf { it.isNotEmpty() }
        if (relayUrl == null || deviceId == null || token == null) {
            hostStatusJob?.cancel()
            hostStatusJob = null
            hostStatusCreds = null
            if (_hostStatuses.value.isNotEmpty()) _hostStatuses.value = emptyMap()
            return
        }
        val creds = RelayStatusCreds(relayUrl, deviceId, token)
        if (creds == hostStatusCreds) return // already polling with these credentials
        hostStatusCreds = creds
        hostStatusJob?.cancel()
        val checker = HostStatusChecker(relayUrl, deviceId, token)
        hostStatusJob = scope.launch {
            while (isActive) {
                val hostIds = relayHostIds()
                if (hostIds.isNotEmpty()) {
                    runCatching { checker.checkAll(hostIds) }
                        .onSuccess { result ->
                            _hostStatuses.value = result.mapValues { it.value.online }
                        }
                }
                delay(HOST_STATUS_POLL_MS)
            }
        }
    }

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

private fun LuminaConfig.toHomeSettings(): HomeSettingsState {
    val profile = StreamQualityProfiles.resolve(streaming)
    return HomeSettingsState(
        autoFindDevices = connectivity.mdnsDiscovery,
        autoConnectEnabled = app.autoConnectEnabled,
        lastConnectedHostName = viewer.lastConnectedHostName,
        tailscaleEnabled = connectivity.tailscaleEnabled,
        phoneViewportDefault = viewer.lastViewportPresetId != ViewportPreset.Full.id,
        hostLiveNotification = app.hostLiveNotification,
        theme = app.theme,
        streamQualityPreset = streaming.qualityPreset,
        highQualityColor = streaming.wideColorEnabled,
        smoothScaling = viewer.smoothScaling,
        streamQualitySummary = "${profile.label} · ${profile.detailLine}",
        frameRateLock = streaming.frameRateLock,
        targetFps = streaming.targetFps,
        requirePin = security.requirePin,
        hasPinSet = !security.pinHash.isNullOrBlank(),
        biometricUnlock = security.biometricUnlock,
        auditLogging = security.auditLogging,
        developerMode = features.developerMode,
        hotCorners = features.hotCorners,
        onDisconnectAction = security.onDisconnectAction,
        trustedHosts = security.trustedHosts,
        lastConnectedHostId = viewer.lastConnectedHostId,
        menuBarIconEnabled = app.menuBarIconEnabled,
        hideDockWhenBackgrounded = app.hideDockWhenBackgrounded,
        turnUrl = connectivity.turnUrl.orEmpty(),
        turnUsername = connectivity.turnUsername.orEmpty(),
        turnCredential = connectivity.turnCredential.orEmpty(),
        collaboration = features.collaboration,
        aiAssist = features.aiAssist,
        printing = features.printing,
        relayUrl = connectivity.relayUrl.orEmpty(),
        relayOnboardingHint = relayOnboardingHintLine(this),
        autoReconnectSessions = app.autoReconnectSessions,
        transportPreference = app.transportPreference,
        codecPreference = streaming.codecPreference,
        resolutionCap = streaming.resolutionCap,
        frameRateCap = streaming.frameRateCap,
        allowCidrList = security.allowCidrList.joinToString(", "),
        maxSessionMinutes = security.maxSessionMinutes,
        idleTimeoutMinutes = security.idleTimeoutMinutes,
        onboardingCompleted = app.onboardingCompleted,
    )
}

/** Pure onboarding copy (mirrors HomeConnectCoordinator.relayOnboardingHint for config→UI mapping). */
private fun relayOnboardingHintLine(config: LuminaConfig): String {
    val relayUrl = config.connectivity.relayUrl?.trim().orEmpty()
    val deviceId = config.connectivity.relayDeviceId?.trim().orEmpty()
    val hasPassword = !config.connectivity.relayDevicePassword.isNullOrBlank() ||
        !config.viewer.relayConnectPassword.isNullOrBlank()
    return when {
        relayUrl.isEmpty() ->
            "Set a relay URL (or LUMINA_DEFAULT_RELAY_URL) to connect over the internet."
        deviceId.isEmpty() ->
            "Start sharing this device to get a 9-digit ID and password for remote viewers."
        hasPassword ->
            "Relay ready — share ID $deviceId and password, or generate a one-time support code."
        else ->
            "Relay registered as $deviceId — share your device ID and password from host mode."
    }
}

fun connectivityPathLabel(path: ConnectivityPath): String = when (path) {
    ConnectivityPath.TAILSCALE -> "Private network"
    ConnectivityPath.MDNS -> "Nearby"
    ConnectivityPath.RELAY -> "Internet"
    ConnectivityPath.WIREGUARD -> "Private network"
    ConnectivityPath.PRECONNECT -> "Saved"
    ConnectivityPath.MANUAL -> "Saved"
    ConnectivityPath.DIRECT_P2P -> "Direct"
}

fun friendlyPlatformLabel(platform: com.luminaflex.domain.model.Platform): String = when (platform) {
    com.luminaflex.domain.model.Platform.MACOS -> "Mac"
    com.luminaflex.domain.model.Platform.WINDOWS -> "Windows PC"
    com.luminaflex.domain.model.Platform.LINUX -> "Linux PC"
    com.luminaflex.domain.model.Platform.ANDROID -> "Android phone"
    com.luminaflex.domain.model.Platform.IOS -> "iPhone"
    com.luminaflex.domain.model.Platform.WEB -> "Web"
}

/** Credentials used to authenticate the relay status poll; a change restarts the poll. */
private data class RelayStatusCreds(val relayUrl: String, val deviceId: String, val token: String)

/** How often [HomeViewModel.hostStatuses] is refreshed from the relay. */
private const val HOST_STATUS_POLL_MS: Long = 15_000L