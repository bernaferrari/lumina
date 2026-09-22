package com.luminaflex.connectivity.usecase

import com.luminaflex.connectivity.rdp.formatRdpHostAddress
import com.luminaflex.connectivity.rdp.isRdpSession
import com.luminaflex.connectivity.rdp.resolveRdpPort
import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.connectivity.vnc.formatVncHostAddress
import com.luminaflex.connectivity.vnc.isVncSession
import com.luminaflex.connectivity.vnc.resolveVncPort
import com.luminaflex.domain.connectivity.HostEndpointResolver
import com.luminaflex.domain.connectivity.SessionTransportPolicy
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.HostPresence
import com.luminaflex.domain.model.toHostRouteKind
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.SessionRole
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.iceServersFromConfig
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.DeviceTrustRepository
import com.luminaflex.domain.security.TrustedHostPolicy
import com.luminaflex.domain.security.CredentialVault
import com.luminaflex.domain.usecase.NegotiateCapabilitiesUseCase
import org.koin.core.annotation.Factory

@Factory
class ConnectToHostUseCase(
    private val configRepository: ConfigRepository,
    private val negotiateCapabilities: NegotiateCapabilitiesUseCase,
    private val endpointResolver: HostEndpointResolver,
    private val credentialVault: CredentialVault? = null,
    private val deviceTrustRepository: DeviceTrustRepository? = null,
) {
    suspend operator fun invoke(
        profile: ConnectionProfile,
        hostCaps: Capability,
        clientCaps: Capability,
        vncPassword: String? = null,
        rdpPassword: String? = null,
    ): NegotiatedSession {
        val config = configRepository.getConfig()
        val pairingCredential =
            deviceTrustRepository?.credentialForHost(profile.hostId)
                ?: credentialVault?.password(profile.hostId)
        TrustedHostPolicy.verifyOrThrow(profile.hostId, config.security.trustedHosts)
        val resolved = endpointResolver.resolve(profile.hostId, profile).getOrThrow()

        val vncSession = isVncSession(profile, resolved.hostAddress)
        val rdpSession = !vncSession && isRdpSession(profile, resolved.hostAddress ?: profile.hostId)
        val relayOnly =
            !vncSession &&
                !rdpSession &&
                resolved.path == ConnectivityPath.RELAY &&
                resolved.hostAddress.isNullOrBlank()
        val relayTransport = resolved.relayTransport ?: SessionTransportPolicy.relayTransportType(config, profile)
        val effectiveHostCaps =
            when {
                vncSession ->
                    com.luminaflex.domain.model.StreamQualityProfiles
                        .vncHostCapability()
                rdpSession ->
                    com.luminaflex.domain.model.StreamQualityProfiles
                        .rdpHostCapability()
                relayOnly -> hostCaps.copy(transport = relayTransport)
                else -> hostCaps
            }
        val effectiveClientCaps =
            when {
                vncSession ->
                    com.luminaflex.domain.model.StreamQualityProfiles
                        .vncClientCapability()
                rdpSession ->
                    com.luminaflex.domain.model.StreamQualityProfiles
                        .rdpClientCapability()
                relayOnly -> clientCaps.copy(transport = relayTransport)
                else -> clientCaps
            }
        val negotiated = negotiateCapabilities(effectiveHostCaps, effectiveClientCaps)
        val agreed =
            when {
                vncSession -> negotiated.copy(transport = TransportType.VNC, e2ee = false)
                rdpSession -> negotiated.copy(transport = TransportType.RDP, e2ee = false)
                else -> negotiated
            }

        val relayEndpoint =
            when {
                resolved.path == ConnectivityPath.RELAY ->
                    resolved.relayEndpoint
                        ?: profile.relayUrl
                        ?: config.connectivity.relayUrl
                else -> resolved.relayEndpoint
            }

        val sessionId = resolved.relaySessionId?.takeIf { it.isNotBlank() } ?: generateSessionId()

        val hostAddress =
            when {
                relayOnly -> null
                vncSession -> {
                    val raw = resolved.hostAddress ?: config.viewer.hostAddress
                    val port = resolveVncPort(profile, raw)
                    val host = requireNotNull(parseHostPort(raw.substringAfter("://"), port)) {
                        "Invalid VNC address"
                    }.host
                    formatVncHostAddress(host, port)
                }
                rdpSession -> {
                    val raw = resolved.hostAddress ?: profile.hostId
                    val port = resolveRdpPort(profile, raw)
                    val host = requireNotNull(parseHostPort(raw.substringAfter("://"), port)) {
                        "Invalid RDP address"
                    }.host
                    formatRdpHostAddress(host, port)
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
            // Endpoint selection identifies a route, not an authenticated host.
            hostPresence = HostPresence.unknown(routeKind = resolved.path.toHostRouteKind()),
            iceServers = iceServers,
            vncAuthMode = profile.vncAuthMode,
            vncUsername = profile.vncUsername,
            vncPassword = vncPassword,
            sshTunnel = profile.sshTunnel,
            useTls = profile.useTls,
            rdpUsername = profile.rdpUsername,
            rdpPassword = rdpPassword,
            rdpDomain = profile.rdpDomain,
            curtainDisplaySleep = config.features.curtainDisplaySleep,
            // Lumina-protocol E2EE credential: only for relay sessions of a
            // Lumina host (VNC/RDP negotiate their own auth); the relay device
            // password is the shared secret both ends already know.
            e2eeCredential =
            if (!vncSession && !rdpSession) {
                resolved.sessionCredential?.takeIf { it.isNotBlank() }
                    ?: pairingCredential?.takeIf { it.isNotBlank() }
                    ?: if (resolved.path == ConnectivityPath.RELAY) {
                        config.viewer.relayConnectPassword?.takeIf { it.isNotBlank() }
                    ?: config.connectivity.relayDevicePassword?.takeIf { it.isNotBlank() }
                    } else null
            } else {
                null
            },
        )
    }

    private fun generateSessionId(): String = "sess_${kotlin.random.Random.nextLong()}_${(1000..9999).random()}"
}
