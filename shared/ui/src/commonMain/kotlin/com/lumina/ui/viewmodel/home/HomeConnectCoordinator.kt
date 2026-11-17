package com.lumina.ui.viewmodel.home

import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.relay.RelayBootstrapClient
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.connectivity.relay.syncRelayBootstrap
import com.lumina.connectivity.vnc.VncMachineStore
import com.lumina.connectivity.vnc.connectionProfileForHost
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.SessionInvitation
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.VncMachine
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.repository.MachineLifecycleRepository
import com.lumina.domain.repository.SavedHostRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.usecase.InvitationLinks
import com.lumina.network.WakeOnLan
import com.lumina.ui.res.Res
import com.lumina.ui.res.aui_transport_label_auto
import com.lumina.ui.res.aui_transport_label_moq
import com.lumina.ui.res.aui_transport_label_quic
import com.lumina.ui.res.aui_transport_label_webrtc
import com.lumina.ui.res.msg_add_a_wake_mac_address_for
import com.lumina.ui.res.msg_couldn_t_wake
import com.lumina.ui.res.msg_transport
import com.lumina.ui.res.msg_wake_packet_sent_to
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlinx.coroutines.CancellationException
import org.koin.core.annotation.Factory

/**
 * Home connect / relay / machine-save helpers (no Orbit). HomeViewModel applies results to UI state.
 */
@Factory
class HomeConnectCoordinator(
    private val configRepository: ConfigRepository,
    private val hostRepository: HostRepository,
    private val sessionRepository: SessionRepository,
    private val machineLifecycleRepository: MachineLifecycleRepository,
    private val savedHostsRepository: SavedHostRepository,
    private val credentialVault: CredentialVault,
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val relayBootstrapClient: RelayBootstrapClient,
    private val vncMachineStore: VncMachineStore,
    private val rdpMachineStore: RdpMachineStore,
    private val hostRegistry: com.lumina.connectivity.registry.HostRegistry? = null,
) {
    fun normalizeRelayUrl(url: String): String? = HomeConnectValidation.normalizeRelayUrl(url)

    fun validateSupportCode(code: String): String? = HomeConnectValidation.validateSupportCode(code)

    fun validateRelayDeviceId(deviceId: String): String? = HomeConnectValidation.validateRelayDeviceId(deviceId)

    fun validateManualAddress(address: String): String? = HomeConnectValidation.validateManualAddress(address)

    suspend fun applyRelayUrl(url: String): String {
        val normalized = normalizeRelayUrl(url) ?: error("empty relay url")
        configRepository.updateConfig { config ->
            HomeConnectValidation.withRelayUrl(config, normalized)
        }
        try {
            syncRelayBootstrap(normalized, relayBootstrapClient, configRepository)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Bootstrap is optional; a temporarily offline relay must remain configurable.
        }
        return normalized
    }

    suspend fun clearRelay() {
        configRepository.updateConfig { config ->
            HomeConnectValidation.withoutRelay(config)
        }
    }

    suspend fun connectWithSupportCode(relayUrl: String, code: String): SupportCodeConnectResult {
        val conn = relayDeviceRegistry.connectWithSupportCode(relayUrl, code)
        return SupportCodeConnectResult(deviceId = conn.deviceId)
    }

    suspend fun prepareRelayDeviceConnect(deviceId: String, password: String, displayName: String) {
        credentialVault.saveRelayPassword(deviceId, displayName, password)
        configRepository.updateConfig { config ->
            config.copy(
                viewer =
                config.viewer.copy(
                    relayConnectPassword = password,
                    relayConnectDeviceId = deviceId,
                    relayConnectUrl = config.connectivity.relayUrl,
                ),
            )
        }
    }

    /**
     * Keeps a Lumina ID's password the way [prepareRelayDeviceConnect] does, so the saved
     * computer opens later exactly as one connected from Home would, without connecting now.
     */
    suspend fun saveRelayDevicePassword(deviceId: String, password: String, displayName: String) {
        credentialVault.saveRelayPassword(deviceId, displayName, password)
        configRepository.updateConfig { config ->
            config.copy(viewer = config.viewer.copy(
                relayConnectPassword = password,
                relayConnectDeviceId = deviceId,
                relayConnectUrl = config.connectivity.relayUrl,
            ))
        }
    }

    suspend fun prepareHostConnect(host: RemoteHost?) {
        host?.let { hostRepository.upsertHost(it) }
    }

    suspend fun saveGliffComputer(gliff: com.lumina.domain.model.GliffProfile, password: String): String {
        val existing = sessionRepository.getProfiles().firstOrNull {
            it.preferredTransport == com.lumina.domain.model.TransportType.GLIFF &&
                it.gliff?.host == gliff.host &&
                it.gliff?.port == gliff.port &&
                it.gliff?.username == gliff.username
        }
        val id = existing?.id ?: "gliff_${kotlin.random.Random.nextLong().toULong().toString(36)}"
        val name = existing?.name ?: gliff.host
        val caps = com.lumina.domain.model.Capability(transport = com.lumina.domain.model.TransportType.GLIFF)
        val profile = (existing ?: com.lumina.domain.model.ConnectionProfile(id = id, name = name, hostId = id))
            .copy(preferredTransport = com.lumina.domain.model.TransportType.GLIFF, gliff = gliff)
        val host = RemoteHost(
            id = id,
            displayName = name,
            platform = com.lumina.domain.model.Platform.LINUX,
            capabilities = caps,
            address = gliff.host,
            port = gliff.port,
            path = com.lumina.domain.model.ConnectivityPath.PRECONNECT,
        )
        machineLifecycleRepository.saveMachineAtomic(profile, host, sshPassword = password)
        return id
    }

    suspend fun saveVncMachine(machine: VncMachine) {
        vncMachineStore.saveMachine(machine)
    }

    suspend fun saveRdpMachine(machine: RdpMachine, password: String?) {
        rdpMachineStore.saveMachine(machine, password)
    }

    suspend fun deleteVncMachine(machine: VncMachine) {
        vncMachineStore.deleteMachine(machine.id)
    }

    suspend fun deleteRdpMachine(machine: RdpMachine) {
        rdpMachineStore.deleteMachine(machine.id)
    }

    suspend fun setSavedHostTransport(hostId: String, preference: TransportPreference, displayName: String) {
        val profiles = sessionRepository.getProfiles()
        val existing = profiles.find { it.hostId == hostId || it.id == hostId }
        val base = existing ?: connectionProfileForHost(hostId, displayName)
        sessionRepository.saveProfile(base.copy(preferredTransportOverride = preference))
    }

    suspend fun removeSavedHost(hostId: String) {
        configRepository.updateConfig { config ->
            config.copy(
                connectivity = config.connectivity.copy(
                    preconnectHosts = config.connectivity.preconnectHosts.filterNot {
                        it.substringBefore('@') ==
                            hostId
                    },
                ),
                viewer = config.viewer.copy(
                    companionFavorites = config.viewer.companionFavorites - hostId,
                    companionDeckLayouts = config.viewer.companionDeckLayouts - hostId,
                ),
                security = config.security.copy(
                    pairingCertificates = config.security.pairingCertificates - hostId,
                    trustedCertFingerprints = config.security.trustedCertFingerprints - hostId,
                ),
            )
        }
        hostRegistry?.remove(hostId)
        machineLifecycleRepository.deleteMachineCascade(hostId)
        credentialVault.removeForHost(hostId)
        savedHostsRepository.deleteByHostId(hostId)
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
        val relayUrl =
            config.connectivity.relayUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
        val deviceId =
            config.connectivity.relayDeviceId
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
        val token =
            config.connectivity.relayDeviceToken
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            relayDeviceRegistry.createSupportCode(relayUrl, deviceId, token).code
        }.getOrNull()
    }

    /**
     * Parses a `lumina://connect?…` app link or `https://relay/#deviceId=…` web URL
     * into a [SessionInvitation]. Returns `null` for anything that is not an
     * invitation link (so unrelated deep links keep flowing through their own handlers).
     */
    fun parseInvitationDeepLink(raw: String): SessionInvitation? = InvitationLinks.parse(raw)

    /** Resolve a legacy invitation without replacing the local relay enrollment. */
    suspend fun applyInvitation(invitation: SessionInvitation): SessionInvitation {
        val relayUrl = invitation.relayUrl?.let {
            normalizeRelayUrl(it) ?: throw IllegalArgumentException("This invitation is damaged. Ask for a new one.")
        }
        val normalized = invitation.copy(relayUrl = relayUrl)
        if (relayUrl != null && relayUrl != configRepository.getConfig().connectivity.relayUrl?.trimEnd('/') &&
            pairedInvitationProfile(normalized) == null
        ) {
            throw IllegalArgumentException("Use the computer’s pairing link to connect through a different relay.")
        }
        return normalized
    }

    private suspend fun pairedInvitationProfile(invitation: SessionInvitation): ConnectionProfile? {
        val relayUrl = invitation.relayUrl ?: return null
        val paired = configRepository.getConfig().security.pairingCertificates
        return sessionRepository.getProfiles().singleOrNull { profile ->
            profile.relayDeviceId == invitation.deviceId &&
                profile.relayUrl?.let(::normalizeRelayUrl) == relayUrl &&
                profile.hostId in paired &&
                profile.browserScreen == null
        }
    }

    suspend fun preparePairedInvitation(invitation: SessionInvitation): String? {
        val profile = pairedInvitationProfile(invitation) ?: return null
        val relayUrl = requireNotNull(invitation.relayUrl)
        val code = invitation.supportCode?.takeIf { it.isNotBlank() }
        if (code != null) {
            val connection = relayDeviceRegistry.connectWithSupportCode(relayUrl, code)
            if (connection.deviceId != invitation.deviceId) {
                relayDeviceRegistry.takeSupportConnection(relayUrl, connection.deviceId)
                error("The invitation code belongs to a different computer.")
            }
        } else {
            val password = requireNotNull(invitation.password).trim()
            require(password.isNotEmpty())
            sessionRepository.saveProfile(profile.copy(relayRoutingPassword = password))
        }
        return profile.hostId
    }

    /**
     * Builds + sends a Wake-on-LAN magic packet for [macAddress] to [broadcastHost].
     * Exposed as a [Result] so the UI can react to success/failure directly.
     */
    suspend fun wakeOnLan(macAddress: String, broadcastHost: String): Result<Unit> {
        val address = macAddress.trim()
        if (address.isEmpty()) {
            return Result.failure(IllegalArgumentException("Missing MAC address"))
        }
        return WakeOnLan.send(macAddress = address, broadcastAddress = broadcastHost)
    }

    suspend fun wakeMessage(machineName: String, mac: String?, broadcastHost: String): UiText {
        val address = mac?.trim().orEmpty()
        if (address.isEmpty()) {
            return uiText(Res.string.msg_add_a_wake_mac_address_for, machineName)
        }
        return wakeOnLan(address, broadcastHost).fold(
            onSuccess = { uiText(Res.string.msg_wake_packet_sent_to, machineName) },
            onFailure = { error -> error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_wake, machineName) },
        )
    }

    fun transportSavedMessage(preference: TransportPreference): UiText = uiText(Res.string.msg_transport, transportLabel(preference))

    private fun transportLabel(preference: TransportPreference): UiText = uiText(
        when (preference) {
            TransportPreference.AUTO -> Res.string.aui_transport_label_auto
            TransportPreference.QUIC -> Res.string.aui_transport_label_quic
            TransportPreference.WEBRTC -> Res.string.aui_transport_label_webrtc
            TransportPreference.MOQ -> Res.string.aui_transport_label_moq
        },
    )

    fun relayOnboardingHint(config: LuminaConfig): RelayOnboardingStatus = HomeConnectValidation.relayOnboardingHint(config)

    data class SupportCodeConnectResult(val deviceId: String)

    typealias RelayOnboardingStatus = HomeConnectValidation.RelayOnboardingStatus
}
