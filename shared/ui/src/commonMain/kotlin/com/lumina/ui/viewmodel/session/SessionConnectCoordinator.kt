package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.usecase.ConnectToHostUseCase
import com.lumina.connectivity.vnc.VncMachineStore
import com.lumina.connectivity.vnc.connectionProfileForHost
import com.lumina.domain.connectivity.SessionTransportPolicy
import com.lumina.domain.model.Capability
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.rust.RustBridgeErrorMapping
import org.koin.core.annotation.Factory

@Factory
class SessionConnectCoordinator(
    private val connectToHost: ConnectToHostUseCase,
    private val sessionRepository: SessionRepository,
    private val vncMachineStore: VncMachineStore,
    private val configRepository: ConfigRepository,
    private val credentialVault: CredentialVault,
    private val hostRepository: com.lumina.domain.repository.HostRepository,
    private val savedHostRepository: com.lumina.domain.repository.SavedHostRepository,
) {
    /** Called only after authentication succeeds; attempts must never replace this history. */
    suspend fun recordSuccessfulConnection(hostId: String, displayName: String) {
        val now = kotlin.time.Clock.System.now()
        configRepository.updateConfig { config ->
            config.copy(
                viewer = config.viewer.copy(
                    lastConnectedHostId = hostId,
                    lastConnectedHostName = displayName,
                    lastConnectedAt = config.viewer.lastConnectedAt + (hostId to now.toEpochMilliseconds()),
                ),
            )
        }
        savedHostRepository.getByHostId(hostId)?.let {
            savedHostRepository.upsert(it.copy(lastConnected = now.toString()))
        }
    }

    /** Remember a computer found by its Sunshine server, under the name Sunshine reports. */
    suspend fun saveSunshineHost(address: String, name: String) {
        hostRepository.upsertHost(
            com.lumina.domain.model.RemoteHost(
                id = sunshineHostId(address),
                displayName = name.ifBlank { address },
                platform = com.lumina.domain.model.Platform.LINUX,
                online = true,
                address = address,
                port = 47989,
                path = com.lumina.domain.model.ConnectivityPath.PRECONNECT,
            ),
        )
    }

    /** Use an already paired identity for the same endpoint, never infer trust from discovery. */
    suspend fun pairedHostForSunshine(address: String): String? {
        val target = sunshineEndpoint(address, sunshineAddress = true)?.host?.lowercase() ?: return null
        val config = configRepository.getConfig()
        val candidates = config.connectivity.preconnectHosts.mapNotNull { entry ->
            val id = entry.substringBefore('@')
            val endpoint = entry.substringAfter('@', "")
            id.takeIf {
                it.startsWith("cert_") &&
                    config.security.pairingCertificates.containsKey(it) &&
                    config.security.trustedCertFingerprints.containsKey(it) &&
                    sunshineEndpoint(endpoint, sunshineAddress = false)?.host?.lowercase() == target
            }
        }.distinct()
        // An endpoint with conflicting paired identities needs an explicit choice.
        return candidates.singleOrNull()
    }

    suspend fun resolveProfile(hostId: String): ConnectionProfile {
        vncMachineStore.profileForHostId(hostId)?.let { return withVaultSshCredential(it) }
        val saved = sessionRepository.getProfiles().find { it.hostId == hostId || it.id == hostId }
        val config = configRepository.getConfig()
        val displayName =
            config.viewer.lastConnectedHostName?.takeIf {
                config.viewer.lastConnectedHostId == hostId
            } ?: savedHostRepository.getByHostId(hostId)?.displayName
                ?: saved?.name ?: hostRepository.getHost(hostId)?.displayName ?: hostId
        return withVaultSshCredential(connectionProfileForHost(hostId, displayName, saved))
    }

    private suspend fun withVaultSshCredential(profile: ConnectionProfile): ConnectionProfile {
        val sshTunnel = profile.sshTunnel ?: return profile
        val inlinePassword = sshTunnel.password
        val sanitized =
            if (!inlinePassword.isNullOrBlank()) {
                // One-time compatibility migration for profiles written before SSH secrets moved to the vault.
                credentialVault.saveSshPassword(profile.id, profile.name, inlinePassword)
                profile.copy(sshTunnel = sshTunnel.copy(password = null)).also { sanitizedProfile ->
                    sessionRepository.saveProfile(sanitizedProfile)
                }
            } else {
                profile
            }
        val password = credentialVault.sshPassword(profile.id)
        return sanitized.copy(sshTunnel = sanitized.sshTunnel?.copy(password = password))
    }

    fun buildClientCaps(config: LuminaConfig, profile: ConnectionProfile): Capability {
        val streaming = config.streaming
        return StreamQualityProfiles.clientCapability(
            streaming,
            SessionTransportPolicy.clientTransportType(config, profile),
        )
    }

    fun isTransientDisconnect(message: String): Boolean = RustBridgeErrorMapping.isReconnectableFailure(message)

    fun humanizeEngineError(message: String?): String = RustBridgeErrorMapping.humanizeFfiFailure(message)

    fun shouldAutoReconnect(config: LuminaConfig, message: String): Boolean = SessionLifecyclePolicy.shouldAutoReconnect(config, message)

    suspend fun negotiateConnect(
        profile: ConnectionProfile,
        config: LuminaConfig,
        vncPassword: String? = null,
        rdpPassword: String? = null,
    ) = connectToHost(
        profile = profile,
        hostCaps = StreamQualityProfiles.hostCapability(),
        clientCaps = buildClientCaps(config, profile),
        vncPassword = vncPassword,
        rdpPassword = rdpPassword,
    )

    suspend fun vncPassword(hostId: String): String? = credentialVault.vncPassword(hostId)

    suspend fun rdpPassword(hostId: String): String? = credentialVault.password(hostId)
}

/** Computers reached only through their Sunshine server are saved as `sunshine://ADDRESS`. */
internal const val SUNSHINE_HOST_PREFIX = "sunshine://"

internal fun sunshineHostId(address: String) = SUNSHINE_HOST_PREFIX + address.trim()

internal fun sunshineAddressOf(hostId: String): String? = hostId.takeIf {
    it.startsWith(SUNSHINE_HOST_PREFIX)
}?.removePrefix(SUNSHINE_HOST_PREFIX)
