package com.luminaflex.connectivity.resolver

import com.luminaflex.connectivity.registry.EndpointAvailability
import com.luminaflex.connectivity.registry.HostRegistry
import com.luminaflex.connectivity.registry.HostRouteState
import com.luminaflex.connectivity.registry.PresenceSource
import com.luminaflex.connectivity.registry.PresenceState
import com.luminaflex.connectivity.registry.RecoveryState
import com.luminaflex.connectivity.registry.RegisteredHost
import com.luminaflex.connectivity.relay.RelayDeviceRegistry
import com.luminaflex.connectivity.relay.isRelayDeviceId
import com.luminaflex.connectivity.tailscale.TailscaleProbe
import com.luminaflex.connectivity.util.PreconnectEntry
import com.luminaflex.connectivity.util.formatHostPort
import com.luminaflex.connectivity.rdp.isRdpSession
import com.luminaflex.connectivity.rdp.resolveRdpPort
import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.connectivity.util.parsePreconnectEntry
import com.luminaflex.connectivity.vnc.VNC_DEFAULT_PORT
import com.luminaflex.connectivity.vnc.formatVncHostAddress
import com.luminaflex.connectivity.vnc.isVncHostId
import com.luminaflex.connectivity.vnc.isVncTransport
import com.luminaflex.connectivity.vnc.resolveVncPort
import com.luminaflex.connectivity.wireguard.WireGuardProbe
import com.luminaflex.domain.connectivity.HostEndpointResolver
import com.luminaflex.domain.connectivity.SessionTransportPolicy
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.HostRouteKind
import com.luminaflex.domain.model.ResolvedEndpoint
import com.luminaflex.domain.model.iceServersFromConfig
import com.luminaflex.domain.repository.ConfigRepository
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
        val relayUrl = profile.relayUrl ?: connectivity.relayUrl
        val pairingCertificate = config.security.pairingCertificates[hostId]

        if (isRelayDeviceId(hostId) && relayUrl != null) {
            relayDeviceRegistry.takeSupportConnection(relayUrl, hostId)?.let { connection ->
                require(connection.agreedTransport == null || connection.agreedTransport.equals("WEBRTC", ignoreCase = true)) {
                    "Unsupported support-session transport"
                }
                return ResolvedEndpoint(
                    hostAddress = null,
                    relayEndpoint = connection.relayEndpoint,
                    relaySessionId = connection.sessionId,
                    relayToken = connection.token,
                    sessionCredential = connection.sessionSecret,
                    relayTransport = com.luminaflex.domain.model.TransportType.WEBRTC,
                    hostCertB64 = connection.hostCertB64,
                    iceServers = connection.iceServers.ifEmpty { connectivity.iceServersFromConfig() },
                    path = ConnectivityPath.RELAY,
                )
            }
            val password =
                config.viewer.relayConnectPassword
                    ?: connectivity.relayDevicePassword?.takeIf { hostId == connectivity.relayDeviceId }
            require(!password.isNullOrBlank()) {
                "Relay device password required for $hostId"
            }
            val connection =
                relayDeviceRegistry.connectToDevice(
                    relayUrl = relayUrl,
                    deviceId = hostId,
                    password = password,
                    transport = SessionTransportPolicy.relayTransportWireName(config, profile),
                )
            val iceServers =
                connection.iceServers.ifEmpty {
                    connectivity.iceServersFromConfig()
                }
            return ResolvedEndpoint(
                hostAddress = null,
                relayEndpoint = connection.relayEndpoint,
                relaySessionId = connection.sessionId,
                relayToken = connection.token,
                hostCertB64 = connection.hostCertB64,
                iceServers = iceServers,
                path = ConnectivityPath.RELAY,
            )
        }

        // A confirmed pairing is authoritative. Discovery refreshes asynchronously and
        // can still contain the old address immediately after reimporting a link.
        // Read the paired endpoint from the same config snapshot as its pinned DER.
        if (pairingCertificate != null) {
            connectivity.preconnectHosts
                .mapNotNull { parsePreconnectEntry(it, defaultPort) }
                .firstOrNull { it.id == hostId }
                ?.let { entry ->
                    return ResolvedEndpoint(
                        hostAddress = formatHostPort(entry.host, entry.port),
                        hostCertB64 = pairingCertificate,
                        path = ConnectivityPath.PRECONNECT,
                    )
            }
        }

        val tailscaleWanted = connectivity.tailscaleEnabled || profile.tailscaleEnabled
        val registered = hostRegistry.get(hostId) ?: hostRegistry.findByName(hostId)
        val cachedPreconnect = connectivity.preconnectHosts
            .mapNotNull { parsePreconnectEntry(it, defaultPort) }
            .firstOrNull { it.id == hostId || it.displayName.equals(hostId, ignoreCase = true) }
        val cachedEndpointAvailable = registered?.address?.isNotBlank() == true || cachedPreconnect != null
        if (!connectivity.directP2P && !profile.tailscaleEnabled) {
            return relayFallbackOrThrow(
                hostId = hostId,
                relayUrl = relayUrl,
                relayFallback = connectivity.relayFallback,
                cachedEndpointAvailable = cachedEndpointAvailable,
                failure = RouteResolutionFailure.DIRECT_ROUTE_DISABLED,
                presenceSource = PresenceSource.NONE,
                routeKind = HostRouteKind.UNKNOWN,
            )
        }
        val tailscaleRouteRequired = profile.tailscaleEnabled ||
            (tailscaleWanted && connectivity.preferTailscaleOverLan)
        if (tailscaleWanted && (connectivity.preferTailscaleOverLan || profile.tailscaleEnabled)) {
            val registeredPort = registered?.port ?: defaultPort
            resolveTailscale(hostId, registeredPort, pairingCertificate)?.let { return it }
            registered?.let { known ->
                resolveTailscale(known.displayName, known.port, pairingCertificate)?.let { return it }
                resolveTailscale(known.id, known.port, pairingCertificate)?.let { return it }
            }
        }

        if (tailscaleRouteRequired) {
            return relayFallbackOrThrow(
                hostId = hostId,
                relayUrl = relayUrl,
                relayFallback = connectivity.relayFallback,
                cachedEndpointAvailable = cachedEndpointAvailable,
                failure = RouteResolutionFailure.TAILSCALE_PEER_UNAVAILABLE,
                presenceSource = PresenceSource.TAILSCALE,
                routeKind = HostRouteKind.TAILNET_UNKNOWN,
            )
        }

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
                    connector = connector,
                )
            ) {
                null -> Unit
                is EndpointSelectionOutcome.Selected -> return selection.asResolvedEndpoint()
                is EndpointSelectionOutcome.Rejected -> {
                    if (selection.failure.kind == EndpointSelectionFailureKind.IDENTITY_MISMATCH ||
                        selection.failure.kind == EndpointSelectionFailureKind.IDENTITY_NOT_VERIFIED
                    ) {
                        throw IllegalStateException("Endpoint identity verification failed for $hostId")
                    }
                    return relayFallbackOrThrow(
                        hostId = hostId,
                        relayUrl = relayUrl,
                        relayFallback = connectivity.relayFallback,
                        cachedEndpointAvailable = cachedEndpointAvailable,
                        failure = RouteResolutionFailure.DIRECT_ENDPOINT_UNAVAILABLE,
                        presenceSource = PresenceSource.NONE,
                        routeKind = HostRouteKind.UNKNOWN,
                    )
                }
            }
        }

        registered?.takeIf { !it.address.isNullOrBlank() }?.let { registered ->
            return ResolvedEndpoint(
                hostAddress = formatHostPort(registered.address, registered.port),
                hostCertB64 = pairingCertificate,
                path = registered.path,
            )
        }

        cachedPreconnect?.let { entry ->
            val address =
                if (entry.port in VNC_DEFAULT_PORT..5999) {
                    formatVncHostAddress(entry.host, entry.port)
                } else {
                    formatHostPort(entry.host, entry.port)
                }
            return ResolvedEndpoint(
                hostAddress = address,
                hostCertB64 = pairingCertificate,
                path = ConnectivityPath.PRECONNECT,
            )
        }

        if (tailscaleWanted) {
            resolveTailscale(hostId, defaultPort, pairingCertificate)?.let { return it }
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

    private suspend fun resolveTailscale(hostId: String, defaultPort: Int, pairingCertificate: String?): ResolvedEndpoint? =
        tailscaleProbe.resolvePeer(hostId)?.let { ip ->
            ResolvedEndpoint(
                hostAddress = formatHostPort(ip, defaultPort),
                hostCertB64 = pairingCertificate,
                path = ConnectivityPath.TAILSCALE,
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
        connector: EndpointCandidateConnector,
    ): EndpointSelectionOutcome? {
        val candidates = buildList {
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
            if (tailscaleWanted) {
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
        if (candidates.isEmpty()) return null

        return EndpointCandidateSelector(connector).select(
            candidates = candidates,
            pinnedIdentity = pairingCertificate?.let {
                PinnedEndpointIdentity(hostId = hostId, certificateB64 = it)
            },
            budget = EndpointConnectionBudget(MAX_CANDIDATE_ATTEMPTS),
        )
    }

    private fun relayFallbackOrThrow(
        hostId: String,
        relayUrl: String?,
        relayFallback: Boolean,
        cachedEndpointAvailable: Boolean,
        failure: RouteResolutionFailure,
        presenceSource: PresenceSource,
        routeKind: HostRouteKind,
    ): ResolvedEndpoint {
        if (relayUrl != null && relayFallback) {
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
        )
    }

    companion object {
        private val LOCAL_HOST_IDS = setOf("local", "default", "manual", "localhost")
        private const val MAX_CANDIDATE_ATTEMPTS = 3
    }
}

private fun withoutProtocolScheme(address: String): String = address.trim().let {
    if (it.startsWith("vnc://", ignoreCase = true) || it.startsWith("rdp://", ignoreCase = true)) it.substring(6) else it
}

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
