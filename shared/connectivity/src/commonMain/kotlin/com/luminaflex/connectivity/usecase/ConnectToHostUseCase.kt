package com.luminaflex.connectivity.usecase

import com.luminaflex.domain.connectivity.HostEndpointResolver
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.SessionRole
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.iceServersFromConfig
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
        val config = configRepository.getConfig()
        TrustedHostPolicy.verifyOrThrow(profile.hostId, config.security.trustedHosts)
        val resolved = endpointResolver.resolve(profile.hostId, profile).getOrThrow()

        val relayOnly = resolved.path == ConnectivityPath.RELAY && resolved.hostAddress.isNullOrBlank()
        val effectiveHostCaps = if (relayOnly) {
            hostCaps.copy(transport = TransportType.WEBRTC)
        } else {
            hostCaps
        }
        val effectiveClientCaps = if (relayOnly) {
            clientCaps.copy(transport = TransportType.WEBRTC)
        } else {
            clientCaps
        }
        val agreed = negotiateCapabilities(effectiveHostCaps, effectiveClientCaps)

        val relayEndpoint = when {
            resolved.path == ConnectivityPath.RELAY -> resolved.relayEndpoint
                ?: profile.relayUrl
                ?: config.connectivity.relayUrl
            else -> resolved.relayEndpoint
        }

        val sessionId = resolved.relaySessionId?.takeIf { it.isNotBlank() } ?: generateSessionId()

        val hostAddress = when {
            relayOnly -> null
            else -> resolved.hostAddress ?: config.viewer.hostAddress
        }

        val iceServers = resolved.iceServers.ifEmpty { config.connectivity.iceServersFromConfig() }

        return NegotiatedSession(
            sessionId = sessionId,
            role = SessionRole.VIEWER,
            hostCapabilities = hostCaps,
            clientCapabilities = clientCaps,
            agreed = agreed,
            relayEndpoint = relayEndpoint,
            relayToken = resolved.relayToken,
            hostAddress = hostAddress,
            certPath = config.viewer.hostCertPath,
            hostCertB64 = resolved.hostCertB64,
            connectionPath = resolved.path,
            iceServers = iceServers,
        )
    }

    private fun generateSessionId(): String =
        "sess_${kotlin.random.Random.nextLong()}_${(1000..9999).random()}"
}