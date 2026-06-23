package com.luminaflex.ui.viewmodel.home

import com.luminaflex.connectivity.relay.RelayDeviceRegistry
import com.luminaflex.connectivity.relay.syncRelayBootstrap
import com.luminaflex.connectivity.relay.RelayBootstrapClient
import com.luminaflex.connectivity.rdp.RdpMachineStore
import com.luminaflex.connectivity.vnc.VncMachineStore
import com.luminaflex.connectivity.vnc.connectionProfileForHost
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.VncMachine
import com.luminaflex.domain.model.userLabel
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.domain.repository.SessionRepository
import com.luminaflex.domain.security.CredentialVault
import com.luminaflex.network.WakeOnLan
import org.koin.core.annotation.Factory

/**
 * Home connect / relay / machine-save helpers (no Orbit). HomeViewModel applies results to UI state.
 */
@Factory
class HomeConnectCoordinator(
    private val configRepository: ConfigRepository,
    private val hostRepository: HostRepository,
    private val sessionRepository: SessionRepository,
    private val credentialVault: CredentialVault,
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val relayBootstrapClient: RelayBootstrapClient,
    private val vncMachineStore: VncMachineStore,
    private val rdpMachineStore: RdpMachineStore,
) {
    fun normalizeRelayUrl(url: String): String? {
        val trimmed = url.trim().trimEnd('/')
        return trimmed.takeIf { it.isNotEmpty() }
    }

    fun validateSupportCode(code: String): String? {
        val trimmed = code.trim()
        return if (trimmed.length == 6) trimmed else null
    }

    fun validateRelayDeviceId(deviceId: String): String? {
        val trimmed = deviceId.trim()
        return if (trimmed.length == 9) trimmed else null
    }

    fun validateManualAddress(address: String): String? =
        address.trim().takeIf { it.isNotEmpty() }

    suspend fun applyRelayUrl(url: String): String {
        val normalized = normalizeRelayUrl(url) ?: error("empty relay url")
        configRepository.updateConfig {
            it.copy(connectivity = it.connectivity.copy(relayUrl = normalized))
        }
        runCatching { syncRelayBootstrap(normalized, relayBootstrapClient, configRepository) }
        return normalized
    }

    suspend fun connectWithSupportCode(relayUrl: String, code: String): SupportCodeConnectResult {
        val conn = relayDeviceRegistry.connectWithSupportCode(relayUrl, code)
        rememberLastHost(conn.deviceId, conn.deviceId)
        return SupportCodeConnectResult(deviceId = conn.deviceId)
    }

    suspend fun prepareRelayDeviceConnect(
        deviceId: String,
        password: String,
        displayName: String,
    ) {
        credentialVault.saveRelayPassword(deviceId, displayName, password)
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = deviceId,
                    lastConnectedHostName = displayName,
                    relayConnectPassword = password,
                ),
            )
        }
    }

    suspend fun prepareHostConnect(hostId: String, displayName: String, host: RemoteHost?) {
        host?.let { hostRepository.upsertHost(it.copy(online = true)) }
        rememberLastHost(hostId, displayName)
    }

    suspend fun prepareAddressConnect(address: String) {
        rememberLastHost(address, address)
    }

    suspend fun prepareVncConnect(machine: VncMachine) {
        rememberLastHost(machine.hostEndpointId(), machine.name)
    }

    suspend fun prepareRdpConnect(machine: RdpMachine) {
        rememberLastHost(machine.hostEndpointId(), machine.name)
    }

    suspend fun saveVncMachine(machine: VncMachine) {
        vncMachineStore.saveMachine(machine)
    }

    suspend fun saveRdpMachine(machine: RdpMachine, password: String?) {
        rdpMachineStore.saveMachine(machine)
        if (!password.isNullOrBlank()) {
            credentialVault.saveRdpPassword(machine.hostEndpointId(), machine.name, password)
        }
    }

    suspend fun setSavedHostTransport(hostId: String, preference: TransportPreference, displayName: String) {
        val profiles = sessionRepository.getProfiles()
        val existing = profiles.find { it.hostId == hostId || it.id == hostId }
        val base = existing ?: connectionProfileForHost(hostId, displayName)
        sessionRepository.saveProfile(base.copy(preferredTransportOverride = preference))
    }

    suspend fun removeSavedHost(hostId: String) {
        hostRepository.removeHost(hostId)
        credentialVault.remove(hostId)
    }

    suspend fun renameSavedHost(hostId: String, displayName: String) {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) return
        val host = hostRepository.getHost(hostId)
        if (host != null) {
            hostRepository.upsertHost(host.copy(displayName = trimmed))
        }
        val config = configRepository.getConfig()
        if (config.connectivity.relayDeviceId == hostId) {
            configRepository.updateConfig {
                it.copy(connectivity = it.connectivity.copy(relayDeviceName = trimmed))
            }
        }
        if (config.viewer.lastConnectedHostId == hostId) {
            configRepository.updateConfig {
                it.copy(viewer = it.viewer.copy(lastConnectedHostName = trimmed))
            }
        }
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

    suspend fun wakeMessage(machineName: String, mac: String?, broadcastHost: String): String {
        val address = mac?.trim().orEmpty()
        if (address.isEmpty()) {
            return "Add a wake MAC address for $machineName"
        }
        return WakeOnLan.send(macAddress = address, broadcastAddress = broadcastHost).fold(
            onSuccess = { "Wake packet sent to $machineName" },
            onFailure = { error -> error.message ?: "Couldn't wake $machineName" },
        )
    }

    fun transportSavedMessage(preference: TransportPreference): String =
        "Transport: ${preference.userLabel()}"

    fun relayOnboardingHint(config: LuminaConfig): RelayOnboardingStatus {
        val relayUrl = config.connectivity.relayUrl?.trim().orEmpty()
        val deviceId = config.connectivity.relayDeviceId?.trim().orEmpty()
        val hasPassword = !config.connectivity.relayDevicePassword.isNullOrBlank() ||
            !config.viewer.relayConnectPassword.isNullOrBlank()
        return when {
            relayUrl.isEmpty() -> RelayOnboardingStatus(
                ready = false,
                message = "Set a relay URL in Settings (or LUMINA_DEFAULT_RELAY_URL) to connect over the internet.",
            )
            deviceId.isEmpty() -> RelayOnboardingStatus(
                ready = false,
                message = "Start sharing this device to get a 9-digit ID and password for remote viewers.",
            )
            else -> RelayOnboardingStatus(
                ready = true,
                message = if (hasPassword) {
                    "Relay ready — share your 9-digit ID and password, or generate a one-time support code."
                } else {
                    "Relay registered as $deviceId — share your device ID and password from host mode."
                },
                deviceId = deviceId,
                relayUrl = relayUrl,
            )
        }
    }

    private suspend fun rememberLastHost(hostId: String, displayName: String) {
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = hostId,
                    lastConnectedHostName = displayName,
                ),
            )
        }
    }

    data class SupportCodeConnectResult(val deviceId: String)

    data class RelayOnboardingStatus(
        val ready: Boolean,
        val message: String,
        val deviceId: String? = null,
        val relayUrl: String? = null,
    )
}
