package com.luminaflex.ui.viewmodel.session

import com.luminaflex.connectivity.usecase.ConnectToHostUseCase
import com.luminaflex.connectivity.vnc.VncMachineStore
import com.luminaflex.connectivity.vnc.connectionProfileForHost
import com.luminaflex.domain.connectivity.SessionTransportPolicy
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.SessionRepository
import com.luminaflex.domain.security.CredentialVault
import com.luminaflex.engine.rust.RustBridgeErrorMapping
import org.koin.core.annotation.Factory

@Factory
class SessionConnectCoordinator(
    private val connectToHost: ConnectToHostUseCase,
    private val sessionRepository: SessionRepository,
    private val vncMachineStore: VncMachineStore,
    private val configRepository: ConfigRepository,
    private val credentialVault: CredentialVault,
) {
    suspend fun resolveProfile(hostId: String): ConnectionProfile {
        vncMachineStore.profileForHostId(hostId)?.let { return withVaultSshCredential(it) }
        val saved = sessionRepository.getProfiles().find { it.hostId == hostId || it.id == hostId }
        val config = configRepository.getConfig()
        val displayName =
            config.viewer.lastConnectedHostName?.takeIf {
                config.viewer.lastConnectedHostId == hostId
            } ?: saved?.name ?: hostId
        return withVaultSshCredential(connectionProfileForHost(hostId, displayName, saved))
    }

    private suspend fun withVaultSshCredential(profile: ConnectionProfile): ConnectionProfile {
        val sshTunnel = profile.sshTunnel
        val inlinePassword = sshTunnel?.password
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
