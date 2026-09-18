package com.luminaflex.connectivity.resolver

import com.luminaflex.connectivity.registry.EndpointAvailability
import com.luminaflex.connectivity.registry.HostRegistry
import com.luminaflex.connectivity.registry.HostRouteState
import com.luminaflex.connectivity.registry.PresenceSource
import com.luminaflex.connectivity.registry.PresenceState
import com.luminaflex.connectivity.registry.RecoveryState
import com.luminaflex.connectivity.relay.RelayDeviceRegistry
import com.luminaflex.connectivity.relay.isRelayDeviceId
import com.luminaflex.connectivity.tailscale.TailscaleProbe
import com.luminaflex.connectivity.util.formatHostPort
import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.connectivity.util.parsePreconnectEntry
import com.luminaflex.connectivity.vnc.VNC_DEFAULT_PORT
import com.luminaflex.connectivity.vnc.formatVncHostAddress
import com.luminaflex.connectivity.vnc.isVncHostId
import com.luminaflex.connectivity.vnc.isVncTransport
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
                isVncTransport(profile) || isVncHostId(hostId) -> connectivity.defaultVncPort
                else -> connectivity.defaultQuicPort
            }
        val relayUrl = profile.relayUrl ?: connectivity.relayUrl
        val pairingCertificate = config.security.pairingCertificates[hostId]

        if (isRelayDeviceId(hostId) && relayUrl != null) {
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

        parseHostPort(hostId, defaultPort)?.let { hostPort ->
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
    }
}
