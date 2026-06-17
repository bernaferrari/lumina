package com.luminaflex.connectivity.usecase

import com.luminaflex.domain.connectivity.HostEndpointResolver
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.SessionRole
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.security.TrustedHostPolicy
import com.luminaflex.domain.usecase.NegotiateCapabilitiesUseCase
import org.koin.core.annotation.Factory

@Factory
class ConnectToHostUseCase(
    private val configRepository: ConfigRepository,
    private val negotiateCapabilities: NegotiateCapabilitiesUseCase,
    private val endpointResolver: HostEndpointResolver,
) {
    suspend operator fun invoke(
        profile: ConnectionProfile,
        hostCaps: Capability,
        clientCaps: Capability,
    ): NegotiatedSession {
        val agreed = negotiateCapabilities(hostCaps, clientCaps)
        val config = configRepository.getConfig()
        TrustedHostPolicy.verifyOrThrow(profile.hostId, config.security.trustedHosts)
        val resolved = endpointResolver.resolve(profile.hostId, profile).getOrThrow()

        val relayEndpoint = when {
            resolved.path == ConnectivityPath.RELAY -> resolved.relayEndpoint
                ?: profile.relayUrl
                ?: config.connectivity.relayUrl
            else -> resolved.relayEndpoint
        }

        return NegotiatedSession(
            sessionId = generateSessionId(),
            role = SessionRole.VIEWER,
            hostCapabilities = hostCaps,
            clientCapabilities = clientCaps,
            agreed = agreed,
            relayEndpoint = relayEndpoint,
            hostAddress = resolved.hostAddress ?: config.viewer.hostAddress,
            certPath = config.viewer.hostCertPath,
            connectionPath = resolved.path,
        )
    }

    private fun generateSessionId(): String =
        "sess_${kotlin.random.Random.nextLong()}_${(1000..9999).random()}"
}