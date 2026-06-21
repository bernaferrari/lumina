package com.luminaflex.ui.viewmodel
import com.luminaflex.domain.model.isImplemented

import com.luminaflex.connectivity.ConnectivityManager
import com.luminaflex.connectivity.rdp.RdpMachineStore
import com.luminaflex.connectivity.rdp.toRdpMachine
import com.luminaflex.connectivity.vnc.VncMachineStore
import com.luminaflex.connectivity.vnc.toVncMachine
import com.luminaflex.connectivity.vnc.connectionProfileForHost
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.VncMachine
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
import com.luminaflex.domain.model.FrameRateOption
import com.luminaflex.domain.model.StreamQualityPreset
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.userLabel
import com.luminaflex.domain.model.toTransportType
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.ui.preview.HostPreviewStore
import com.luminaflex.network.WakeOnLan
import com.luminaflex.ui.platform.interactionLogPlatformId
import com.luminaflex.ui.platform.readHostCertBase64
import com.luminaflex.ui.platform.supportsHostMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    val autoReconnectSessions: Boolean = true,
    val transportPreference: TransportPreference = TransportPreference.AUTO,
)

data class HomeState(
    val hosts: List<RemoteHost> = emptyList(),
    val savedHosts: List<RemoteHost> = emptyList(),
    val nearbyHosts: List<RemoteHost> = emptyList(),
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
    val vncMachines: List<VncMachine> = emptyList(),
    val addVncMachineSheetVisible: Boolean = false,
    val rdpMachines: List<RdpMachine> = emptyList(),
    val addRdpMachineSheetVisible: Boolean = false,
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
    private val hostRepository: HostRepository,
    private val relayDeviceRegistry: RelayDeviceRegistry,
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
            configRepository.observeConfig().collectLatest { config ->
                intent {
                    reduce {
                        state.copy(
                            settings = config.toHomeSettings(),
                            relayUrl = config.connectivity.relayUrl,
                            relayDeviceId = config.connectivity.relayDeviceId,
                            relayDevicePassword = config.connectivity.relayDevicePassword,
                            relayDeviceName = config.connectivity.relayDeviceName,
                        )
                    }
                }
                ensureRelayDeviceRegistered(config)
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
        val trimmed = url.trim().trimEnd('/')
        if (trimmed.isEmpty()) return@intent
        updateConfig { it.copy(connectivity = it.connectivity.copy(relayUrl = trimmed)) }
        runCatching { syncRelayBootstrap(trimmed, relayBootstrapClient, configRepository) }
        reduce {
            state.copy(
                relayUrl = trimmed,
                error = null,
                settings = state.settings.copy(relayUrl = trimmed),
            )
        }
        discoverHosts(showErrors = false)
    }

    fun connectToRelayWithSupportCode(code: String) = intent {
        val trimmed = code.trim()
        if (trimmed.length != 6) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter the 6-digit support code."))
            return@intent
        }
        val relayUrl = state.relayUrl ?: configRepository.getConfig().connectivity.relayUrl
        if (relayUrl.isNullOrBlank()) {
            postSideEffect(HomeSideEffect.ShowMessage("Set a relay URL in Settings first."))
            return@intent
        }
        try {
            val conn = relayDeviceRegistry.connectWithSupportCode(relayUrl, trimmed)
            configRepository.updateConfig { c ->
                c.copy(
                    viewer = c.viewer.copy(
                        lastConnectedHostId = conn.deviceId,
                        lastConnectedHostName = conn.deviceId,
                    ),
                )
            }
            postSideEffect(HomeSideEffect.NavigateToSession(conn.deviceId))
        } catch (e: Exception) {
            postSideEffect(HomeSideEffect.ShowMessage(e.message ?: "Invalid or expired code"))
        }
    }

    fun removeSavedHost(hostId: String) = intent {
        hostRepository.removeHost(hostId)
        credentialVault.remove(hostId)
        postSideEffect(HomeSideEffect.ShowMessage("Removed from My computers"))
        discoverHosts(showErrors = false)
    }

    fun setSavedHostTransport(hostId: String, preference: TransportPreference) = intent {
        val profiles = sessionRepository.getProfiles()
        val existing = profiles.find { it.hostId == hostId || it.id == hostId }
        val host = hostRepository.getHost(hostId)
            ?: state.savedHosts.find { it.id == hostId }
            ?: state.hosts.find { it.id == hostId }
        val displayName = host?.displayName ?: hostId
        val base = existing ?: connectionProfileForHost(hostId, displayName)
        sessionRepository.saveProfile(base.copy(preferredTransportOverride = preference))
        postSideEffect(HomeSideEffect.ShowMessage("Transport: ${preference.userLabel()}"))
    }

    fun renameSavedHost(hostId: String, displayName: String) = intent {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) return@intent
        val host = hostRepository.getHost(hostId)
        if (host != null) {
            hostRepository.upsertHost(host.copy(displayName = trimmed))
        }
        val config = configRepository.getConfig()
        if (config.connectivity.relayDeviceId == hostId) {
            updateConfig { it.copy(connectivity = it.connectivity.copy(relayDeviceName = trimmed)) }
        }
        if (config.viewer.lastConnectedHostId == hostId) {
            updateConfig { it.copy(viewer = it.viewer.copy(lastConnectedHostName = trimmed)) }
        }
        postSideEffect(HomeSideEffect.ShowMessage("Renamed to $trimmed"))
        discoverHosts(showErrors = false)
    }

    suspend fun createHostSupportCode(): String? {
        val config = configRepository.getConfig()
        val relayUrl = config.connectivity.relayUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val deviceId = config.connectivity.relayDeviceId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val token = config.connectivity.relayDeviceToken?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            relayDeviceRegistry.createSupportCode(relayUrl, deviceId, token).code
        }.getOrNull()
    }

    fun connectToRelayDevice(deviceId: String, password: String) = intent {
        val trimmedId = deviceId.trim()
        val trimmedPassword = password.trim()
        if (trimmedId.length != 9) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter a 9-digit device ID."))
            return@intent
        }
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
        credentialVault.saveRelayPassword(trimmedId, displayName, trimmedPassword)
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = trimmedId,
                    lastConnectedHostName = displayName,
                    relayConnectPassword = trimmedPassword,
                ),
            )
        }
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = state.settings.copy(lastConnectedHostName = trimmedId),
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(trimmedId))
    }

    fun connectToAddress(address: String) = intent {
        val trimmed = address.trim()
        if (trimmed.isEmpty()) {
            postSideEffect(HomeSideEffect.ShowMessage("Enter an IP address or hostname."))
            return@intent
        }
        interactionLogger.action("screen.home", "host.connect_manual", mapOf("address" to trimmed))
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = trimmed,
                    lastConnectedHostName = trimmed,
                ),
            )
        }
        reduce {
            state.copy(
                connectionStatus = ConnectionStatus.CONNECTING,
                settings = state.settings.copy(lastConnectedHostName = trimmed),
            )
        }
        postSideEffect(HomeSideEffect.NavigateToSession(trimmed))
    }

    fun openAddVncMachineSheet() = intent {
        reduce { state.copy(addVncMachineSheetVisible = true) }
    }

    fun closeAddVncMachineSheet() = intent {
        reduce { state.copy(addVncMachineSheetVisible = false) }
    }

    fun saveVncMachine(machine: VncMachine) = intent {
        vncMachineStore.saveMachine(machine)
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
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = machine.hostEndpointId(),
                    lastConnectedHostName = machine.name,
                ),
            )
        }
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
        rdpMachineStore.saveMachine(machine)
        if (!password.isNullOrBlank()) {
            credentialVault.saveRdpPassword(machine.hostEndpointId(), machine.name, password)
        }
        refreshRdpMachines()
        reduce { state.copy(addRdpMachineSheetVisible = false) }
        postSideEffect(HomeSideEffect.ShowMessage("Saved ${machine.name}"))
    }

    fun wakeVncMachine(machine: VncMachine) = intent {
        val mac = machine.wakeMacAddress?.trim().orEmpty()
        if (mac.isEmpty()) {
            postSideEffect(HomeSideEffect.ShowMessage("Add a wake MAC address for ${machine.name}"))
            return@intent
        }
        val message = WakeOnLan.send(macAddress = mac, broadcastAddress = machine.host).fold(
            onSuccess = { "Wake packet sent to ${machine.name}" },
            onFailure = { error -> error.message ?: "Couldn't wake ${machine.name}" },
        )
        postSideEffect(HomeSideEffect.ShowMessage(message))
    }

    fun wakeRdpMachine(machine: RdpMachine) = intent {
        val mac = machine.wakeMacAddress?.trim().orEmpty()
        if (mac.isEmpty()) {
            postSideEffect(HomeSideEffect.ShowMessage("Add a wake MAC address for ${machine.name}"))
            return@intent
        }
        val message = WakeOnLan.send(macAddress = mac, broadcastAddress = machine.host).fold(
            onSuccess = { "Wake packet sent to ${machine.name}" },
            onFailure = { error -> error.message ?: "Couldn't wake ${machine.name}" },
        )
        postSideEffect(HomeSideEffect.ShowMessage(message))
    }

    fun connectToRdpMachine(machine: RdpMachine) = intent {
        interactionLogger.action(
            "screen.home",
            "rdp.connect",
            mapOf("host_id" to machine.hostEndpointId(), "name" to machine.name),
        )
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = machine.hostEndpointId(),
                    lastConnectedHostName = machine.name,
                ),
            )
        }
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
        host?.let { hostRepository.upsertHost(it.copy(online = true)) }
        interactionLogger.setSessionContext(hostId = hostId)
        interactionLogger.action("screen.home", "host.connect", mapOf("host_id" to hostId, "host_name" to displayName))
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = hostId,
                    lastConnectedHostName = displayName,
                ),
            )
        }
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

    fun exportSettingsYaml() = intent {
        interactionLogger.action("sheet.settings", "config.export_yaml")
        val yaml = configRepository.exportToYaml()
        postSideEffect(HomeSideEffect.CopyConfigYaml(yaml))
    }

    fun setAutoFindDevices(enabled: Boolean) = intent {
        updateConfig { it.copy(connectivity = it.connectivity.copy(mdnsDiscovery = enabled)) }
        reduce { state.copy(settings = state.settings.copy(autoFindDevices = enabled)) }
        if (enabled) discoverHosts(showErrors = false)
    }

    fun setAutoConnectEnabled(enabled: Boolean) = intent {
        updateConfig { it.copy(app = it.app.copy(autoConnectEnabled = enabled)) }
        reduce { state.copy(settings = state.settings.copy(autoConnectEnabled = enabled)) }
    }

    fun setTailscaleEnabled(enabled: Boolean) = intent {
        updateConfig { it.copy(connectivity = it.connectivity.copy(tailscaleEnabled = enabled)) }
        reduce { state.copy(settings = state.settings.copy(tailscaleEnabled = enabled)) }
        if (enabled) enableTailscale()
    }

    fun setPhoneViewportDefault(enabled: Boolean) = intent {
        val presetId = if (enabled) ViewportPreset.IPhone15Pro.id else ViewportPreset.Full.id
        updateConfig { it.copy(viewer = it.viewer.copy(lastViewportPresetId = presetId)) }
        reduce { state.copy(settings = state.settings.copy(phoneViewportDefault = enabled)) }
    }

    fun setHostLiveNotification(enabled: Boolean) = intent {
        updateConfig { it.copy(app = it.app.copy(hostLiveNotification = enabled)) }
        reduce { state.copy(settings = state.settings.copy(hostLiveNotification = enabled)) }
    }

    fun setTheme(theme: String) = intent {
        updateConfig { it.copy(app = it.app.copy(theme = theme)) }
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
        updateConfig { config ->
            config.copy(streaming = config.streaming.copy(frameRateLock = enabled))
        }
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
        updateConfig { it.copy(security = it.security.copy(biometricUnlock = enabled)) }
        reduce { state.copy(settings = state.settings.copy(biometricUnlock = enabled)) }
    }

    fun setAuditLogging(enabled: Boolean) = intent {
        updateConfig { it.copy(security = it.security.copy(auditLogging = enabled)) }
        reduce { state.copy(settings = state.settings.copy(auditLogging = enabled)) }
    }

    fun setDeveloperMode(enabled: Boolean) = intent {
        updateConfig { it.copy(features = it.features.copy(developerMode = enabled)) }
        reduce { state.copy(settings = state.settings.copy(developerMode = enabled)) }
    }

    fun setMenuBarIconEnabled(enabled: Boolean) = intent {
        updateConfig { it.copy(app = it.app.copy(menuBarIconEnabled = enabled)) }
        reduce { state.copy(settings = state.settings.copy(menuBarIconEnabled = enabled)) }
    }

    fun setHideDockWhenBackgrounded(enabled: Boolean) = intent {
        updateConfig { it.copy(app = it.app.copy(hideDockWhenBackgrounded = enabled)) }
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
        autoReconnectSessions = app.autoReconnectSessions,
        transportPreference = app.transportPreference,
    )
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