package com.lumina.connectivity.usecase

import com.lumina.connectivity.pairing.browserScreenHostId
import com.lumina.connectivity.pairing.browserScreenOrigin
import com.lumina.connectivity.pairing.validBrowserScreenCredential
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
import kotlin.time.Clock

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
        require(profile.pairingExpiresAtEpochMs?.let { it > Clock.System.now().toEpochMilliseconds() } != false) {
            "Invitation expired. Ask the owner for a new invitation."
        }
        val config = configRepository.getConfig()
        if (profile.preferredTransport == TransportType.GLIFF) {
            val gliff = requireNotNull(profile.gliff) { "Missing Gliff connection details" }
            require(gliff.host.isNotBlank() && gliff.username.isNotBlank() && gliff.port in 1..65535) {
                "Invalid Gliff connection details"
            }
            val password = credentialVault?.sshPassword(profile.id)
                ?.takeIf { it.isNotBlank() }
                ?: error("Enter the computer password again")
            val caps = Capability(
                transport = TransportType.GLIFF,
                videoCodec = com.lumina.domain.model.VideoCodec.H264,
                bidirectionalAudio = false, bidirectionalVideo = false,
                fileTransfer = false, clipboardFiles = false, collaboration = false,
                recording = false, printing = false, e2ee = false,
            )
            return NegotiatedSession(
                sessionId = generateSessionId(),
                role = SessionRole.VIEWER,
                hostCapabilities = caps,
                clientCapabilities = caps,
                agreed = caps,
                hostAddress = gliff.host,
                gliff = gliff,
                gliffPassword = password,
            )
        }
        val endpointCredential = deviceTrustRepository?.credentialForHost(profile.hostId)
        val pairingCredential = endpointCredential ?: credentialVault?.password(profile.hostId)
        TrustedHostPolicy.verifyOrThrow(profile.hostId, config.security.trustedHosts)
        val browserScreen = profile.browserScreen
        if (browserScreen != null) {
            val grant = deviceTrustRepository?.list(profile.hostId)?.singleOrNull {
                it.status == com.lumina.domain.model.DeviceTrustStatus.ACTIVE
            }
            require(
                grant != null &&
                    grant.deviceId == browserScreen.deviceId &&
                    grant.permissions == setOf(com.lumina.domain.model.DeviceTrustPermission.VIEW) &&
                    endpointCredential != null &&
                    validBrowserScreenCredential(endpointCredential) &&
                    profile.hostId == browserScreenHostId(browserScreen, endpointCredential) &&
                    !profile.directP2P &&
                    profile.relayDeviceId == browserScreen.deviceId &&
                    profile.relayUrl == browserScreen.relayOrigin &&
                    profile.relayRoutingPassword == null &&
                    browserScreenOrigin(browserScreen.applicationOrigin) == browserScreen.applicationOrigin &&
                    browserScreenOrigin(browserScreen.relayOrigin) == browserScreen.relayOrigin,
            ) {
                "Confirm this screen invitation in Add computer before connecting."
            }
        }
        val resolved = endpointResolver.resolve(profile.hostId, profile).getOrThrow()
        if (browserScreen != null) {
            require(
                resolved.path == ConnectivityPath.RELAY &&
                    resolved.hostAddress == null &&
                    !resolved.relayToken.isNullOrBlank() &&
                    !resolved.relaySessionId.isNullOrBlank() &&
                    resolved.relayEndpoint?.let { browserScreenOrigin(it) == browserScreen.relayOrigin } == true &&
                    endpointCredential != resolved.relayToken &&
                    endpointCredential != resolved.sessionCredential,
            ) {
                "This screen invitation could not establish a trusted relay route."
            }
        }

        val vncSession = isVncSession(profile, resolved.hostAddress)
        val rdpSession = !vncSession && isRdpSession(profile, resolved.hostAddress ?: profile.hostId)
        val relayOnly =
            !vncSession &&
                !rdpSession &&
                resolved.path == ConnectivityPath.RELAY &&
                resolved.hostAddress.isNullOrBlank()
        if (relayOnly) {
            // A routing password or relay-minted session secret proves nothing
            // about the computer. Only confirmed, locally stored pairing does.
            val grant = deviceTrustRepository?.list(profile.hostId)
                ?.singleOrNull { it.status == com.lumina.domain.model.DeviceTrustStatus.ACTIVE }
            require(
                grant != null &&
                    grant.deviceId !in setOf("legacy", "anonymous") &&
                    !endpointCredential.isNullOrBlank() &&
                    (browserScreen != null || config.security.pairingCertificates[profile.hostId] != null) &&
                    endpointCredential != profile.relayRoutingPassword &&
                    endpointCredential != config.viewer.relayConnectPassword &&
                    endpointCredential != config.connectivity.relayDevicePassword,
            ) {
                "Pair this computer with its pairing link before connecting through a relay."
            }
        }
        val relayTransport = resolved.relayTransport ?: SessionTransportPolicy.relayTransportType(config, profile)
        require(!relayOnly || relayTransport == TransportType.WEBRTC) {
            "This paired connection needs WebRTC. Choose Automatic or WebRTC in connection settings."
        }
        val effectiveHostCaps =
            when {
                vncSession ->
                    com.lumina.domain.model.StreamQualityProfiles
                        .vncHostCapability()
                rdpSession ->
                    com.lumina.domain.model.StreamQualityProfiles
                        .rdpHostCapability()
                browserScreen != null -> hostCaps.copy(
                    transport = TransportType.WEBRTC,
                    bidirectionalAudio = false,
                    bidirectionalVideo = false,
                    fileTransfer = false,
                    clipboardFiles = false,
                    collaboration = false,
                    recording = false,
                    printing = false,
                )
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
            pairingAuthority = profile.pairingAuthority,
            role = SessionRole.VIEWER,
            hostCapabilities = if (browserScreen == null) hostCaps else effectiveHostCaps,
            clientCapabilities = clientCaps,
            agreed = agreed,
            relayEndpoint = relayEndpoint,
            relayToken = resolved.relayToken,
            hostAddress = hostAddress,
            // The bundled development identity is not evidence of a remote
            // computer's identity. Pairing supplies a certificate per host;
            // an explicitly configured certificate path remains supported.
            certPath = config.viewer.hostCertPath.takeUnless {
                browserScreen != null || it == ViewerSettings().hostCertPath || it.isBlank()
            },
            hostCertB64 = if (browserScreen !=
                null
            ) {
                null
            } else if (relayOnly) {
                config.security.pairingCertificates[profile.hostId]
            } else {
                resolved.hostCertB64
            },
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
            vncTlsFingerprint = profile.vncTlsFingerprint,
            rdpUsername = profile.rdpUsername,
            rdpPassword = rdpPassword,
            rdpDomain = profile.rdpDomain,
            rdpTlsFingerprint = profile.rdpTlsFingerprint,
            // Relay fields authorize routing only. They never replace a locally
            // paired endpoint credential, including in a support session.
            e2eeCredential =
            if (!vncSession && !rdpSession) {
                (if (relayOnly) endpointCredential else pairingCredential)?.takeIf { it.isNotBlank() }
            } else {
                null
            },
        )
    }

    private fun generateSessionId(): String = "sess_${kotlin.random.Random.nextLong()}_${(1000..9999).random()}"
}
