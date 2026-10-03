package com.lumina.connectivity.usecase

import com.lumina.connectivity.rdp.formatRdpHostAddress
import com.lumina.connectivity.rdp.isRdpSession
import com.lumina.connectivity.rdp.resolveRdpPort
import com.lumina.connectivity.util.parseHostPort
import com.lumina.connectivity.vnc.formatVncHostAddress
import com.lumina.connectivity.vnc.isVncSession
import com.lumina.connectivity.vnc.resolveVncPort
import com.lumina.domain.connectivity.HostEndpointResolver
import com.lumina.domain.connectivity.SessionTransportPolicy
import com.lumina.domain.model.Capability
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.ViewerSettings
import com.lumina.domain.model.iceServersFromConfig
import com.lumina.domain.model.toHostRouteKind
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.DeviceTrustRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.TrustedHostPolicy
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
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
                    com.lumina.domain.model.StreamQualityProfiles
                        .vncHostCapability()
                rdpSession ->
                    com.lumina.domain.model.StreamQualityProfiles
                        .rdpHostCapability()
                relayOnly -> hostCaps.copy(transport = relayTransport)
                else -> hostCaps
            }
        val effectiveClientCaps =
            when {
                vncSession ->
                    com.lumina.domain.model.StreamQualityProfiles
                        .vncClientCapability()
                rdpSession ->
                    com.lumina.domain.model.StreamQualityProfiles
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
            // The bundled development identity is not evidence of a remote
            // computer's identity. Pairing supplies a certificate per host;
            // an explicitly configured certificate path remains supported.
            certPath = config.viewer.hostCertPath.takeUnless { it == ViewerSettings().hostCertPath || it.isBlank() },
            hostCertB64 = resolved.hostCertB64,
            hostAddressCandidates = resolved.hostAddressCandidates.takeIf {
                agreed.transport == TransportType.QUIC && !resolved.hostCertB64.isNullOrBlank() && relayEndpoint == null
            }.orEmpty(),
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
                    } else {
                        null
                    }
            } else {
                null
            },
        )
    }

    private fun generateSessionId(): String = "sess_${kotlin.random.Random.nextLong()}_${(1000..9999).random()}"
}
