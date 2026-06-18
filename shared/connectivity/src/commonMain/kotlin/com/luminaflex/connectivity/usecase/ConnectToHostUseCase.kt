package com.luminaflex.connectivity.usecase

import com.luminaflex.connectivity.vnc.formatVncHostAddress
import com.luminaflex.connectivity.vnc.isVncSession
import com.luminaflex.connectivity.vnc.resolveVncPort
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
        vncPassword: String? = null,
    ): NegotiatedSession {
        val config = configRepository.getConfig()
        TrustedHostPolicy.verifyOrThrow(profile.hostId, config.security.trustedHosts)
        val resolved = endpointResolver.resolve(profile.hostId, profile).getOrThrow()

        val vncSession = isVncSession(profile, resolved.hostAddress)
        val relayOnly = !vncSession &&
            resolved.path == ConnectivityPath.RELAY &&
            resolved.hostAddress.isNullOrBlank()
        val effectiveHostCaps = when {
            vncSession -> com.luminaflex.domain.model.StreamQualityProfiles.vncHostCapability()
            relayOnly -> hostCaps.copy(transport = TransportType.WEBRTC)
            else -> hostCaps
        }
        val effectiveClientCaps = when {
            vncSession -> com.luminaflex.domain.model.StreamQualityProfiles.vncClientCapability()
            relayOnly -> clientCaps.copy(transport = TransportType.WEBRTC)
            else -> clientCaps
        }
        val negotiated = negotiateCapabilities(effectiveHostCaps, effectiveClientCaps)
        val agreed = if (vncSession) {
            negotiated.copy(transport = TransportType.VNC, e2ee = false)
        } else {
            negotiated
        }

        val relayEndpoint = when {
            resolved.path == ConnectivityPath.RELAY -> resolved.relayEndpoint
                ?: profile.relayUrl
                ?: config.connectivity.relayUrl
            else -> resolved.relayEndpoint
        }

        val sessionId = resolved.relaySessionId?.takeIf { it.isNotBlank() } ?: generateSessionId()

        val hostAddress = when {
            relayOnly -> null
            vncSession -> {
                val raw = resolved.hostAddress ?: config.viewer.hostAddress
                val port = resolveVncPort(profile, raw)
                val host = raw
                    .removePrefix("vnc://")
                    .substringAfterLast('@')
                    .substringBeforeLast(':')
                formatVncHostAddress(host, port)
            }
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
            vncAuthMode = profile.vncAuthMode,
            vncUsername = profile.vncUsername,
            vncPassword = vncPassword,
            sshTunnel = profile.sshTunnel,
            useTls = profile.useTls,
        )
    }

    private fun generateSessionId(): String =
        "sess_${kotlin.random.Random.nextLong()}_${(1000..9999).random()}"
}