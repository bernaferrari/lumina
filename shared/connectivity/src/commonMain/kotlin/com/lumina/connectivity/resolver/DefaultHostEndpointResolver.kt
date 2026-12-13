package com.lumina.connectivity.resolver

import com.lumina.connectivity.pairing.browserScreenOrigin
import com.lumina.connectivity.rdp.isRdpSession
import com.lumina.connectivity.rdp.resolveRdpPort
import com.lumina.connectivity.registry.EndpointAvailability
import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.registry.HostRouteState
import com.lumina.connectivity.registry.PresenceSource
import com.lumina.connectivity.registry.PresenceState
import com.lumina.connectivity.registry.RecoveryState
import com.lumina.connectivity.registry.RegisteredHost
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.connectivity.relay.isRelayDeviceId
import com.lumina.connectivity.relay.manualRelayHostId
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.tailscale.bareHostForPeerMatching
import com.lumina.connectivity.tailscale.diagnoseUnreachableTailnet
import com.lumina.connectivity.tailscale.isTailscaleAddress
import com.lumina.connectivity.tailscale.isTailscaleDnsName
import com.lumina.connectivity.util.PreconnectEntry
import com.lumina.connectivity.util.formatHostPort
import com.lumina.connectivity.util.parseHostPort
import com.lumina.connectivity.util.parsePreconnectEntry
import com.lumina.connectivity.vnc.VNC_DEFAULT_PORT
import com.lumina.connectivity.vnc.formatVncHostAddress
import com.lumina.connectivity.vnc.isVncHostId
import com.lumina.connectivity.vnc.isVncTransport
import com.lumina.connectivity.vnc.resolveVncPort
import com.lumina.connectivity.wireguard.WireGuardProbe
import com.lumina.domain.connectivity.HostEndpointResolver
import com.lumina.domain.connectivity.SessionTransportPolicy
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.ResolvedEndpoint
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.relayRoutingPasswordFor
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.security.CredentialVault
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import org.koin.core.annotation.Singleton

@Singleton(binds = [HostEndpointResolver::class])
class DefaultHostEndpointResolver(
    private val configRepository: ConfigRepository,
    private val hostRegistry: HostRegistry,
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val tailscaleProbe: TailscaleProbe,
    private val wireguardProbe: WireGuardProbe,
    /** Optional socket/probe boundary; null preserves the legacy resolve-only behavior. */
    private val candidateConnector: EndpointCandidateConnector? = null,
    private val credentialVault: CredentialVault? = null,
) : HostEndpointResolver {
    override suspend fun resolve(hostId: String, profile: ConnectionProfile): Result<ResolvedEndpoint> = try {
        Result.success(resolveInternal(hostId, profile))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    private suspend fun resolveInternal(hostId: String, profile: ConnectionProfile): ResolvedEndpoint {
        val config = configRepository.getConfig()
        val connectivity = config.connectivity
        val defaultPort =
            when {
                isVncTransport(profile) || isVncHostId(hostId) -> resolveVncPort(
                    profile.copy(vncPort = profile.vncPort.takeUnless { it == VNC_DEFAULT_PORT } ?: connectivity.defaultVncPort),
                    hostId,
                )
                isRdpSession(profile, hostId) -> resolveRdpPort(profile, hostId)
                else -> connectivity.defaultQuicPort
            }
        val legacyRelayUrl = config.viewer.relayConnectUrl?.takeIf {
            isRelayDeviceId(hostId) && config.viewer.relayConnectDeviceId == hostId
        }
        val relayUrl = profile.relayUrl ?: legacyRelayUrl ?: connectivity.relayUrl
        val pairingCertificate = config.security.pairingCertificates[hostId]

        profile.browserScreen?.let { route ->
            require(!profile.directP2P && hostId.startsWith("browser_")) { "Invalid screen invitation authority" }
            require(
                browserScreenOrigin(route.applicationOrigin) == route.applicationOrigin &&
                    browserScreenOrigin(route.relayOrigin) == route.relayOrigin &&
                    route.deviceId.matches(Regex("[0-9]{9}")) &&
                    route.supportCode.matches(Regex("[0-9]{6}")),
            ) {
                "Invalid screen invitation route"
            }
            val connection = relayDeviceRegistry.takeSupportConnection(route.relayOrigin, route.deviceId)
                ?: relayDeviceRegistry.connectWithSupportCode(route.relayOrigin, route.supportCode)
            require(connection.deviceId == route.deviceId) { "This invitation is for another screen. Ask the owner for a new invitation." }
            require(connection.agreedTransport == null || connection.agreedTransport.equals("WEBRTC", true)) {
                "This screen invitation needs WebRTC"
            }
            require(browserScreenOrigin(connection.relayEndpoint) == route.relayOrigin) {
                "The invitation relay returned an untrusted signaling address"
            }
            return ResolvedEndpoint(
                hostAddress = null,
                relayEndpoint = connection.relayEndpoint,
                relaySessionId = connection.sessionId,
                relayToken = connection.token,
                hostCertB64 = null,
                sessionCredential = null,
                relayTransport = com.lumina.domain.model.TransportType.WEBRTC,
                iceServers = connection.iceServers,
                path = ConnectivityPath.RELAY,
            )
        }

        val supportDeviceId = profile.relayDeviceId ?: hostId.takeIf(::isRelayDeviceId)
        if (supportDeviceId != null && relayUrl != null) {
            relayDeviceRegistry.takeSupportConnection(relayUrl, supportDeviceId)?.let { connection ->
                requireRelayOrigin(relayUrl, connection.relayEndpoint)
                require(connection.deviceId == supportDeviceId) { "Support session belongs to another computer" }
                require(connection.agreedTransport == null || connection.agreedTransport.equals("WEBRTC", ignoreCase = true)) {
                    "Unsupported support-session transport"
                }
                return ResolvedEndpoint(
                    hostAddress = null,
                    relayEndpoint = connection.relayEndpoint,
                    relaySessionId = connection.sessionId,
                    relayToken = connection.token,
                    // A relay secret cannot authenticate the remote computer.
                    sessionCredential = null,
                    relayTransport = com.lumina.domain.model.TransportType.WEBRTC,
                    hostCertB64 = pairingCertificate,
                    iceServers = connection.iceServers,
                    path = ConnectivityPath.RELAY,
                )
            }
        }

        val manualDeviceId = hostId.takeIf(::isRelayDeviceId) ?: profile.relayDeviceId?.takeIf { id ->
            profile.relayUrl?.let { manualRelayHostId(it, id) } == hostId
        }
        if (manualDeviceId != null && relayUrl != null) {
            val scopedId = manualRelayHostId(relayUrl, manualDeviceId)
            val password =
                scopedId?.let { credentialVault?.relayPassword(it) }
                    ?: profile.relayRoutingPassword?.takeIf { profile.relayUrl != null }
                    ?: config.relayRoutingPasswordFor(manualDeviceId, relayUrl)
            require(!password.isNullOrBlank()) {
                "Relay device password required for $hostId"
            }
            val connection =
                relayDeviceRegistry.connectToDevice(
                    relayUrl = relayUrl,
                    deviceId = manualDeviceId,
                    password = password,
                    transport = SessionTransportPolicy.relayTransportWireName(config, profile),
                )
            requireRelayOrigin(relayUrl, connection.relayEndpoint)
            return ResolvedEndpoint(
                hostAddress = null,
                relayEndpoint = connection.relayEndpoint,
                relaySessionId = connection.sessionId,
                relayToken = connection.token,
                hostCertB64 = pairingCertificate,
                iceServers = connection.iceServers,
                path = ConnectivityPath.RELAY,
            )
        }

        // A confirmed pairing is authoritative. Discovery refreshes asynchronously and
        // can still contain the old address immediately after reimporting a link.
        // Read the paired endpoint from the same config snapshot as its pinned DER.
        // Preconnect entries are written by display name (the human-visible host
        // name), so a match is by entry id or via the registry's display name.
        val registered = hostRegistry.get(hostId) ?: hostRegistry.findByName(hostId)
        val preconnectMatchesHost: (PreconnectEntry) -> Boolean = { entry ->
            entry.id == hostId ||
                entry.displayName.equals(hostId, ignoreCase = true) ||
                (registered != null && entry.displayName.equals(registered.displayName, ignoreCase = true))
        }
        val tailscaleWanted = connectivity.tailscaleEnabled || profile.tailscaleEnabled
        val tailscaleRouteRequired = profile.tailscaleEnabled ||
            (tailscaleWanted && connectivity.preferTailscaleOverLan)
        val entries = connectivity.preconnectHosts.mapNotNull { parsePreconnectEntry(it, defaultPort) }
        // A display name may be shared by different computers. Only entries
        // keyed by the pinned identity can supply alternate connection routes.
        val exact = entries.filter { it.id == hostId }
        val cachedPreconnect = exact.firstOrNull() ?: entries.firstOrNull(preconnectMatchesHost)
        if (pairingCertificate != null && connectivity.directP2P && profile.directP2P) {
            val saved = exact.ifEmpty { listOfNotNull(cachedPreconnect) }
                .filter { !tailscaleRouteRequired || isTailscaleAddress(it.host) || isTailscaleDnsName(it.host) }
                .map { formatHostPort(it.host, it.port) }
                .distinct()
            if (saved.isNotEmpty()) {
                val candidates = if (!tailscaleRouteRequired && !isVncTransport(profile) &&
                    !isVncHostId(hostId) && !isRdpSession(profile, hostId)
                ) {
                    val nearby = hostRegistry.nearbyRoutesFor(hostId).map { formatHostPort(it.address, it.port) }
                    pairedRouteCandidates(saved, nearby)
                } else {
                    emptyList()
                }
                return ResolvedEndpoint(
                    hostAddress = saved.first(),
                    hostCertB64 = pairingCertificate,
                    path = ConnectivityPath.PRECONNECT,
                    hostAddressCandidates = candidates,
                )
            }
        }

        val cachedEndpointAvailable = registered?.address?.isNotBlank() == true || cachedPreconnect != null
        if ((!connectivity.directP2P || !profile.directP2P) && !profile.tailscaleEnabled) {
            return relayFallbackOrThrow(
                profile = profile,
                hostId = hostId,
                relayUrl = relayUrl,
                relayFallback = connectivity.relayFallback,
                cachedEndpointAvailable = cachedEndpointAvailable,
                failure = RouteResolutionFailure.DIRECT_ROUTE_DISABLED,
                presenceSource = PresenceSource.NONE,
                routeKind = HostRouteKind.UNKNOWN,
            )
        }

        // A newly discovered native computer needs owner approval before any
        // authenticated session. Its advertised UDP endpoint is sufficient to
        // reach that approval step; a TCP liveness probe cannot prove QUIC is
        // unavailable. Keep it unpinned so the session's pairing gate still runs.
        // Cached/name-matched endpoints and existing pins keep the normal policy.
        if (pairingCertificate == null &&
            !tailscaleRouteRequired &&
            registered?.id == hostId &&
            registered.path == ConnectivityPath.MDNS &&
            registered.transport == TransportType.QUIC &&
            registered.routeState.presenceSource == PresenceSource.MDNS &&
            registered.routeState.presence == PresenceState.PRESENT &&
            !isVncTransport(profile) &&
            !isVncHostId(hostId) &&
            !isRdpSession(profile, hostId)
        ) {
            EndpointCandidate.parse(
                rawAddress = formatHostPort(registered.address, registered.port),
                defaultPort = defaultPort,
                route = EndpointCandidateRoute.LAN,
                path = ConnectivityPath.MDNS,
            )?.let { candidate ->
                return ResolvedEndpoint(hostAddress = candidate.hostAddress, path = ConnectivityPath.MDNS)
            }
        }

        // A typed tailnet endpoint needs no peer listing (unavailable on Android).
        // Parse the port before classifying the host and let the session resolve MagicDNS.
        val explicitTailnet = if (tailscaleWanted) {
            val address = if (hostId in LOCAL_HOST_IDS) config.viewer.hostAddress else hostId
            EndpointCandidate.parse(
                rawAddress = withoutProtocolScheme(address),
                defaultPort = defaultPort,
                route = EndpointCandidateRoute.TAILNET,
                path = ConnectivityPath.TAILSCALE,
            )?.takeIf { isTailscaleAddress(it.host) || isTailscaleDnsName(it.host) }
        } else {
            null
        }
        if (explicitTailnet != null && candidateConnector == null) {
            return ResolvedEndpoint(
                hostAddress = explicitTailnet.hostAddress,
                hostCertB64 = pairingCertificate,
                path = explicitTailnet.path,
            )
        }

        // Tailnet listings are route hints, not proof that Lumina is listening.
        // Production carries all eligible hints to the authenticated session
        // handshake. Discovery must not mark any deferred route as online.
        candidateConnector?.let { connector ->
            when (
                val selection = selectDirectCandidate(
                    hostId = hostId,
                    defaultPort = defaultPort,
                    pairingCertificate = pairingCertificate,
                    registered = registered,
                    cachedPreconnect = cachedPreconnect,
                    tailscaleWanted = tailscaleWanted,
                    wireguardEnabled = connectivity.wireguardEnabled,
                    manualAddress = config.viewer.hostAddress,
                    explicitTailnet = explicitTailnet,
                    connector = connector,
                    tailnetOnly = tailscaleRouteRequired,
                    transport = when {
                        isVncTransport(profile) || isVncHostId(hostId) -> TransportType.VNC
                        isRdpSession(profile, hostId) -> TransportType.RDP
                        else -> TransportType.QUIC
                    },
                )
            ) {
                null -> Unit
                is EndpointSelectionOutcome.Selected -> return selection.asResolvedEndpoint()
                is EndpointSelectionOutcome.Deferred -> return selection.asResolvedEndpoint()
                is EndpointSelectionOutcome.Rejected -> {
                    if (selection.failure.kind == EndpointSelectionFailureKind.IDENTITY_MISMATCH ||
                        selection.failure.kind == EndpointSelectionFailureKind.IDENTITY_NOT_VERIFIED
                    ) {
                        throw IllegalStateException("Endpoint identity verification failed for $hostId")
                    }
                    if (!tailscaleRouteRequired) {
                        // When the failure is a tailscale-routed attempt (a
                        // 100.x/ULA candidate, a *.ts.net name), the local
                        // daemon usually knows WHY it could not be reached —
                        // signed out, wrong tailnet, peer offline. That precise
                        // copy replaces a bare "timed out" for the user. The
                        // diagnosis runs LAZILY: a relay fallback never pays
                        // for (or silently drops) a `tailscale status` spawn.
                        return relayFallbackOrThrow(
                            profile = profile,
                            hostId = hostId,
                            relayUrl = relayUrl,
                            relayFallback = connectivity.relayFallback,
                            cachedEndpointAvailable = cachedEndpointAvailable,
                            failure = RouteResolutionFailure.DIRECT_ENDPOINT_UNAVAILABLE,
                            presenceSource = PresenceSource.NONE,
                            routeKind = HostRouteKind.UNKNOWN,
                            detail = if (tailnetRouteAttempted(hostId, selection.attempts)) {
                                { tailscaleProbe.diagnoseUnreachableTailnet(tailnetIdentityNames(hostId, registered)) }
                            } else {
                                null
                            },
                        )
                    }
                    // A required tailnet route that failed probing is unavailable;
                    // falling through reports that instead of dialing LAN addresses.
                }
            }
        }

        if (tailscaleRouteRequired) {
            // The one cached form that still satisfies an explicit tailnet route:
            // an entry whose tailnet address an authenticated result verified.
            registered
                ?.takeIf {
                    !it.address.isNullOrBlank() && it.path == ConnectivityPath.TAILSCALE && !it.isUnverifiedTailnetCandidate
                }
                ?.let { known ->
                    return ResolvedEndpoint(
                        hostAddress = formatHostPort(known.address, known.port),
                        hostCertB64 = pairingCertificate,
                        path = ConnectivityPath.TAILSCALE,
                    )
                }
            return relayFallbackOrThrow(
                profile = profile,
                hostId = hostId,
                relayUrl = relayUrl,
                relayFallback = connectivity.relayFallback,
                cachedEndpointAvailable = cachedEndpointAvailable,
                failure = RouteResolutionFailure.TAILSCALE_PEER_UNAVAILABLE,
                presenceSource = PresenceSource.TAILSCALE,
                routeKind = HostRouteKind.TAILNET_UNKNOWN,
                detail = { tailscaleProbe.diagnoseUnreachableTailnet(tailnetIdentityNames(hostId, registered)) },
            )
        }

        // Pinned/manual endpoints outrank the discovery cache: a paired host or a
        // manually addressed one keeps working after its registry entry goes stale,
        // so try the cached preconnect first and keep the registry address as the
        // fallback. Unpinned hosts keep the historical registry-first order.
        val preferPinnedEndpoint = pairingCertificate != null ||
            (hostId in LOCAL_HOST_IDS && !config.viewer.hostAddress.isNullOrBlank())
        val cachedPreconnectEndpoint = cachedPreconnect?.let { entry ->
            ResolvedEndpoint(
                hostAddress =
                if (entry.port in VNC_DEFAULT_PORT..5999) {
                    formatVncHostAddress(entry.host, entry.port)
                } else {
                    formatHostPort(entry.host, entry.port)
                },
                hostCertB64 = pairingCertificate,
                path = ConnectivityPath.PRECONNECT,
            )
        }
        val registeredEndpoint = registered
            // An unverified tailnet candidate has an address-shaped cache entry,
            // but it is not a Lumina endpoint claim; the connector path above is
            // the only honest way to try it.
            ?.takeIf { !it.address.isNullOrBlank() && !it.isUnverifiedTailnetCandidate }
            ?.let { known ->
                ResolvedEndpoint(
                    hostAddress = formatHostPort(known.address, known.port),
                    hostCertB64 = pairingCertificate,
                    path = known.path,
                )
            }
        if (preferPinnedEndpoint) {
            cachedPreconnectEndpoint?.let { return it }
            registeredEndpoint?.let { return it }
        } else {
            registeredEndpoint?.let { return it }
            cachedPreconnectEndpoint?.let { return it }
        }

        if (connectivity.wireguardEnabled) {
            wireguardProbe.resolvePeer(hostId, config = null)?.let { ip ->
                return ResolvedEndpoint(
                    hostAddress = formatHostPort(ip, defaultPort),
                    hostCertB64 = pairingCertificate,
                    path = ConnectivityPath.WIREGUARD,
                )
            }
        }

        parseHostPort(withoutProtocolScheme(hostId), defaultPort)?.let { hostPort ->
            return ResolvedEndpoint(
                hostAddress = formatHostPort(hostPort.host, hostPort.port),
                hostCertB64 = pairingCertificate,
                path = ConnectivityPath.DIRECT_P2P,
            )
        }

        if (hostId in LOCAL_HOST_IDS) {
            val manual = config.viewer.hostAddress
            parseHostPort(manual, defaultPort)?.let { hostPort ->
                return ResolvedEndpoint(
                    hostAddress = formatHostPort(hostPort.host, hostPort.port),
                    hostCertB64 = pairingCertificate,
                    path = ConnectivityPath.MANUAL,
                )
            }
        }

        if (!connectivity.directP2P) {
            return relayFallbackOrThrow(
                profile = profile,
                hostId = hostId,
                relayUrl = relayUrl,
                relayFallback = connectivity.relayFallback,
                cachedEndpointAvailable = cachedEndpointAvailable,
                failure = RouteResolutionFailure.DIRECT_ROUTE_DISABLED,
                presenceSource = PresenceSource.NONE,
                routeKind = HostRouteKind.UNKNOWN,
            )
        }

        return ResolvedEndpoint(
            hostAddress = formatHostPort(hostId, defaultPort),
            path = ConnectivityPath.DIRECT_P2P,
        )
    }

    private suspend fun selectDirectCandidate(
        hostId: String,
        defaultPort: Int,
        pairingCertificate: String?,
        registered: RegisteredHost?,
        cachedPreconnect: PreconnectEntry?,
        tailscaleWanted: Boolean,
        wireguardEnabled: Boolean,
        manualAddress: String?,
        explicitTailnet: EndpointCandidate?,
        connector: EndpointCandidateConnector,
        tailnetOnly: Boolean,
        transport: TransportType,
    ): EndpointSelectionOutcome? {
        val candidates = buildList {
            if (explicitTailnet != null) {
                add(explicitTailnet)
                return@buildList
            }
            registered
                ?.takeIf { it.address.isNotBlank() && it.path != ConnectivityPath.RELAY }
                ?.let { known ->
                    EndpointCandidate.parse(
                        rawAddress = formatHostPort(known.address, known.port),
                        defaultPort = defaultPort,
                        route = known.path.toCandidateRoute(),
                        path = known.path,
                    )?.let(::add)
                }
            cachedPreconnect?.let { entry ->
                EndpointCandidate.parse(
                    rawAddress = formatHostPort(entry.host, entry.port),
                    defaultPort = defaultPort,
                    route = EndpointCandidateRoute.LAN,
                    path = ConnectivityPath.PRECONNECT,
                )?.let(::add)
            }
            if (wireguardEnabled) {
                wireguardProbe.resolvePeer(hostId, config = null)?.let { ip ->
                    EndpointCandidate.parse(
                        rawAddress = formatHostPort(ip, defaultPort),
                        defaultPort = defaultPort,
                        route = EndpointCandidateRoute.LAN,
                        path = ConnectivityPath.WIREGUARD,
                    )?.let(::add)
                }
            }
            if (tailscaleWanted || tailnetOnly) {
                buildList {
                    add(hostId)
                    registered?.let {
                        add(it.displayName)
                        add(it.id)
                    }
                }.distinct().forEach { tailnetHostId ->
                    tailscaleProbe.resolvePeer(tailnetHostId)?.let { ip ->
                        EndpointCandidate.parse(
                            rawAddress = formatHostPort(ip, registered?.port ?: defaultPort),
                            defaultPort = defaultPort,
                            route = EndpointCandidateRoute.TAILNET,
                            path = ConnectivityPath.TAILSCALE,
                        )?.let(::add)
                    }
                }
            }
            if (hostId in LOCAL_HOST_IDS) {
                EndpointCandidate.parse(
                    rawAddress = manualAddress.orEmpty(),
                    defaultPort = defaultPort,
                    route = EndpointCandidateRoute.LAN,
                    path = ConnectivityPath.MANUAL,
                )?.let(::add)
            }
            EndpointCandidate.parse(
                rawAddress = withoutProtocolScheme(hostId),
                defaultPort = defaultPort,
                route = EndpointCandidateRoute.DNS,
                path = ConnectivityPath.DIRECT_P2P,
            )?.let(::add)
        }
        // An explicit tailnet route only admits tailnet candidates: a LAN address
        // must not silently satisfy a route the caller asked to keep on the tailnet.
        val eligible = if (tailnetOnly) candidates.filter { it.route == EndpointCandidateRoute.TAILNET } else candidates
        if (eligible.isEmpty()) return null

        return EndpointCandidateSelector(connector).select(
            candidates = eligible.map { it.copy(transport = transport) },
            pinnedIdentity = pairingCertificate?.let {
                PinnedEndpointIdentity(hostId = hostId, certificateB64 = it)
            },
            budget = EndpointConnectionBudget(MAX_CANDIDATE_ATTEMPTS),
        )
    }

    private suspend fun relayFallbackOrThrow(
        profile: ConnectionProfile,
        hostId: String,
        relayUrl: String?,
        relayFallback: Boolean,
        cachedEndpointAvailable: Boolean,
        failure: RouteResolutionFailure,
        presenceSource: PresenceSource,
        routeKind: HostRouteKind,
        detail: (suspend () -> String?)? = null,
    ): ResolvedEndpoint {
        if (relayUrl != null && relayFallback) {
            profile.relayDeviceId?.let { routingId ->
                require(isRelayDeviceId(routingId)) { "Invalid paired relay routing id" }
                val config = configRepository.getConfig()
                val password = profile.relayRoutingPassword?.takeIf { profile.relayUrl != null }
                    ?: config.relayRoutingPasswordFor(routingId, relayUrl)
                require(!password.isNullOrBlank()) { "Enter this computer's relay routing password." }
                val connection = relayDeviceRegistry.connectToDevice(
                    relayUrl,
                    routingId,
                    password,
                    SessionTransportPolicy.relayTransportWireName(config, profile),
                )
                requireRelayOrigin(relayUrl, connection.relayEndpoint)
                return ResolvedEndpoint(
                    hostAddress = null,
                    relayEndpoint = connection.relayEndpoint,
                    relaySessionId = connection.sessionId,
                    relayToken = connection.token,
                    hostCertB64 = config.security.pairingCertificates[hostId],
                    iceServers = connection.iceServers,
                    path = ConnectivityPath.RELAY,
                )
            }
            return ResolvedEndpoint(
                hostAddress = null,
                relayEndpoint = relayUrl,
                path = ConnectivityPath.RELAY,
            )
        }

        throw RouteResolutionException(
            hostId = hostId,
            failure = failure,
            state = HostRouteState(
                endpointAvailability = if (cachedEndpointAvailable) EndpointAvailability.CACHED else EndpointAvailability.NONE,
                presenceSource = presenceSource,
                presence = PresenceState.UNKNOWN,
                recovery = RecoveryState.RETRY_ROUTE,
                routeKind = routeKind,
            ),
            // Invoked only on the throw path: the diagnosis (a possible CLI
            // spawn) is never paid for a connect that proceeds via relay.
            detail = detail?.invoke(),
        )
    }

    companion object {
        private val LOCAL_HOST_IDS = setOf("local", "default", "manual", "localhost")
        private const val MAX_CANDIDATE_ATTEMPTS = 3
    }
}

private fun requireRelayOrigin(requestedUrl: String, signalingUrl: String) {
    val requested = Url(requestedUrl)
    val signaling = Url(signalingUrl)
    val transport = when (signaling.protocol.name) {
        "ws" -> "http"
        "wss" -> "https"
        else -> signaling.protocol.name
    }
    require(
        requested.protocol.name == transport &&
            requested.host.equals(signaling.host, true) &&
            requested.port == signaling.port &&
            signaling.user.isNullOrEmpty() &&
            signaling.password.isNullOrEmpty(),
    ) { "The connection returned a different relay" }
}

private fun withoutProtocolScheme(address: String): String = address.trim().let {
    if (it.startsWith("vnc://", ignoreCase = true) || it.startsWith("rdp://", ignoreCase = true)) it.substring(6) else it
}

/**
 * Whether the resolve attempt actually pointed at a tailnet destination: a
 * dialed TAILNET-route candidate, any candidate on a CGNAT/ULA tailnet
 * address (such hosts can be cached under other routes), or a *.ts.net name.
 * Only then is a Tailscale-daemon diagnosis meaningful.
 */
internal fun tailnetRouteAttempted(hostId: String, attempts: List<EndpointAttempt>): Boolean = attempts.any { attempt ->
    attempt.candidate.route == EndpointCandidateRoute.TAILNET ||
        isTailscaleAddress(attempt.candidate.host) ||
        isTailscaleDnsName(attempt.candidate.host)
} ||
    isTailscaleDnsName(bareHostForPeerMatching(hostId))

/** Every name the wanted host may be known by inside a tailnet peer listing. */
internal fun tailnetIdentityNames(hostId: String, registered: RegisteredHost?): List<String> = buildList {
    add(hostId)
    registered?.let {
        add(it.displayName)
        add(it.id)
        // A cached tailnet address is how IP-known hosts are recognized.
        add(it.address)
    }
}.distinct()

private fun ConnectivityPath.toCandidateRoute(): EndpointCandidateRoute = when (this) {
    ConnectivityPath.TAILSCALE -> EndpointCandidateRoute.TAILNET
    ConnectivityPath.MANUAL,
    ConnectivityPath.MDNS,
    ConnectivityPath.DIRECT_P2P,
    ConnectivityPath.WIREGUARD,
    ConnectivityPath.PRECONNECT,
    -> EndpointCandidateRoute.LAN
    ConnectivityPath.RELAY -> EndpointCandidateRoute.LAN
}

// Native resolution tries four routes. Preserve the primary even with two
// nearby interfaces and multiple saved addresses. See paired-routes.txt.
internal fun pairedRouteCandidates(saved: List<String>, nearby: List<String>): List<String> {
    val primary = saved.firstOrNull() ?: return emptyList()
    val ordered = (nearby.distinct().take(2) + saved.drop(1) + primary).distinct()
    if (ordered.size < 2) return emptyList()
    return if (primary in ordered.take(4)) ordered.take(4) else ordered.take(3) + primary
}
