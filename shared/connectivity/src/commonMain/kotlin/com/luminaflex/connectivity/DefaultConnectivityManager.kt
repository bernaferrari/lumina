package com.luminaflex.connectivity

import com.luminaflex.connectivity.discovery.MdnsDiscovery
import com.luminaflex.connectivity.platform.platformSupportsMdnsDiscovery
import com.luminaflex.connectivity.platform.localIpv4Addresses
import com.luminaflex.connectivity.registry.HostRegistry
import com.luminaflex.connectivity.registry.HostRouteState
import com.luminaflex.connectivity.registry.PresenceSource
import com.luminaflex.connectivity.registry.RecoveryState
import com.luminaflex.connectivity.registry.RegisteredHost
import com.luminaflex.connectivity.relay.RelayClient
import com.luminaflex.connectivity.relay.RelayDeviceRegistry
import com.luminaflex.connectivity.tailscale.TailscaleProbe
import com.luminaflex.connectivity.util.formatHostPort
import com.luminaflex.connectivity.util.parsePreconnectEntry
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.DiscoverySighting
import com.luminaflex.domain.model.HostPresence
import com.luminaflex.domain.model.HostRouteKind
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.engine.platform.PlatformRust
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton

@Singleton(binds = [ConnectivityManager::class])
class DefaultConnectivityManager(
    private val configRepository: ConfigRepository,
    private val mdns: MdnsDiscovery,
    private val relay: RelayClient,
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val hostRegistry: HostRegistry,
    private val tailscaleProbe: TailscaleProbe,
    private val hostRepository: HostRepository,
) : ConnectivityManager {
    private val connectionState = MutableStateFlow(ConnectionState())

    override fun observeConnectionState(): Flow<ConnectionState> = connectionState.asStateFlow()

    override suspend fun discoverHosts(forceLocalDiscovery: Boolean, localOnly: Boolean): List<RemoteHost> {
        val config = configRepository.getConfig()
        val connectivity = config.connectivity
        connectionState.value = connectionState.value.copy(mode = ConnectionMode.MDNS_DISCOVERY)

        val discovered = mutableListOf<RegisteredHost>()
        var discoveryFailed = false
        var localDiscoveryFailed = (forceLocalDiscovery || localOnly) && !platformSupportsMdnsDiscovery

        if ((connectivity.mdnsDiscovery || forceLocalDiscovery || localOnly) && platformSupportsMdnsDiscovery) {
            val localResult = runDiscovery { mdns.discover() }
            if (localResult.isFailure) {
                discoveryFailed = true
                localDiscoveryFailed = true
            } else {
                localResult.getOrThrow().forEach { host ->
                    discovered +=
                        RegisteredHost(
                            id = host.id,
                            displayName = host.name,
                            address = host.address,
                            port = host.port,
                            platform = host.platform,
                            path = ConnectivityPath.MDNS,
                            routeState = HostRouteState.observed(PresenceSource.MDNS),
                        )
                }
            }
            val vncResult = runDiscovery {
                withContext(Dispatchers.Default) { PlatformRust.vncDiscoverHosts(timeoutMs = 2_500) }
            }
            if (vncResult.isFailure) {
                discoveryFailed = true
            } else {
                vncResult.getOrThrow().forEach { host ->
                    discovered +=
                        RegisteredHost(
                            id = host.id,
                            displayName = host.name,
                            address = host.address,
                            port = host.port,
                            platform =
                            runCatching { Platform.valueOf(host.platform.uppercase()) }
                                .getOrDefault(Platform.MACOS),
                            path = ConnectivityPath.MDNS,
                            transport = TransportType.VNC,
                            routeState = HostRouteState.observed(PresenceSource.MDNS),
                        )
                }
            }
        }

        if (!localOnly && connectivity.tailscaleEnabled) {
            val tailscaleResult = runDiscovery { tailscaleProbe.status() }
            if (tailscaleResult.isFailure) {
                discoveryFailed = true
            } else {
                val tailscale = tailscaleResult.getOrThrow()
                tailscale.peers.forEach { peer ->
                    discovered +=
                        RegisteredHost(
                            id = peer.hostName.ifBlank { peer.id },
                            displayName = peer.hostName.ifBlank { peer.dnsName ?: peer.id },
                            address = peer.tailscaleIp,
                            port = connectivity.defaultQuicPort,
                            platform = Platform.LINUX,
                            path = ConnectivityPath.TAILSCALE,
                            routeState = HostRouteState.observed(
                                PresenceSource.TAILSCALE,
                                present = peer.online,
                            ),
                        )
                }
            }
        }

        connectivity.preconnectHosts.takeUnless { localOnly }.orEmpty()
            .mapNotNull { parsePreconnectEntry(it, connectivity.defaultQuicPort) }
            .forEach { entry ->
                discovered +=
                    RegisteredHost(
                        id = entry.id,
                        displayName = hostRepository.getHost(entry.id)?.displayName ?: entry.displayName,
                        address = entry.host,
                        port = entry.port,
                        platform = Platform.LINUX,
                        path = ConnectivityPath.PRECONNECT,
                        routeState = HostRouteState.cached(ConnectivityPath.PRECONNECT),
                    )
            }

        connectivity.relayUrl?.trim()?.takeIf { !localOnly && it.isNotEmpty() }?.let { relayUrl ->
            val relayResult = runDiscovery { relayDeviceRegistry.listDevices(relayUrl) }
            if (relayResult.isFailure) {
                discoveryFailed = true
            } else {
                relayResult.getOrThrow().forEach { device ->
                    discovered +=
                        RegisteredHost(
                            id = device.id,
                            displayName = device.name.ifBlank { device.id },
                            address = relayUrl,
                            port = connectivity.defaultQuicPort,
                            platform =
                            runCatching { Platform.valueOf(device.platform.uppercase()) }
                                .getOrDefault(Platform.LINUX),
                            path = ConnectivityPath.RELAY,
                            routeState = HostRouteState.observed(
                                PresenceSource.RELAY,
                                present = device.online,
                            ),
                        )
                    if (device.pinned) {
                        hostRepository.upsertHost(
                            RemoteHost(
                                id = device.id,
                                displayName = device.name.ifBlank { device.id },
                                platform =
                                runCatching { Platform.valueOf(device.platform.uppercase()) }
                                    .getOrDefault(Platform.LINUX),
                                online = false,
                                path = ConnectivityPath.RELAY,
                                address = relayUrl,
                                port = connectivity.defaultQuicPort,
                                presence = if (device.online) {
                                    HostPresence.discovered(
                                        DiscoverySighting.PRODUCT_RELAY,
                                        HostRouteKind.PRODUCT_RELAY,
                                    )
                                } else {
                                    HostPresence.unknown(HostRouteKind.PRODUCT_RELAY)
                                },
                            ),
                        )
                    }
                }
            }
        }

        if (connectivity.preferTailscaleOverLan && connectivity.tailscaleEnabled) {
            discovered.sortBy { if (it.path == ConnectivityPath.TAILSCALE) 0 else 1 }
        }

        // Match actual interface addresses, never names (two computers can share a name).
        // Re-read per scan so switching networks does not hide an unrelated endpoint.
        val localAddresses = localIpv4Addresses()
        val current = discovered.filterNot {
            it.path == ConnectivityPath.MDNS && it.address in localAddresses
        }.distinctBy { it.id }
        hostRegistry.upsertAll(current)
        // A local-only scan makes no claim about relay/tailnet presence.
        val untouchedIds = if (localOnly) {
            hostRegistry.snapshot().filter { it.path != ConnectivityPath.MDNS }.map { it.id }.toSet()
        } else {
            emptySet()
        }
        hostRegistry.markUndiscovered(
            discoveredIds = current.map { it.id }.toSet() + untouchedIds,
            recovery = if (discoveryFailed) {
                RecoveryState.RETRY_DISCOVERY
            } else {
                RecoveryState.NONE
            },
        )

        val hosts = hostRegistry.toRemoteHosts(
            discoveredIds = current.map { it.id }.toSet(),
            preserveCachedEndpoints = discoveryFailed || localOnly,
            localAddresses = localAddresses,
        )
        // A failed backend is not an authoritative empty result. Publish the retained
        // cache with its presence claims cleared so a transient outage cannot erase saved
        // hosts or leave stale entries looking online.
        hostRepository.publishDiscovered(hosts)
        connectionState.value =
            connectionState.value.copy(
                mode = if (hosts.isEmpty()) ConnectionMode.IDLE else ConnectionMode.MDNS_DISCOVERY,
                endpoint = hosts.firstOrNull()?.address,
            )
        if ((forceLocalDiscovery || localOnly) && localDiscoveryFailed) throw NearbyDiscoveryException()
        return hosts
    }

    private suspend fun <T> runDiscovery(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Throwable) {
        Result.failure(error)
    }

    /**
     * Resolves the target endpoint for a P2P session. QUIC is opened by [com.luminaflex.engine.protocol.ProtocolEngine]
     * via Rust — not here.
     */
    override suspend fun connectP2P(hostId: String): P2PSession {
        connectionState.value = connectionState.value.copy(mode = ConnectionMode.DIRECT_P2P)
        val config = configRepository.getConfig()
        val registered = hostRegistry.get(hostId) ?: hostRegistry.findByName(hostId)
        val remoteEndpoint =
            registered?.let { formatHostPort(it.address, it.port) }
                ?: "$hostId:${config.connectivity.defaultQuicPort}"

        connectionState.value =
            connectionState.value.copy(
                mode = registered?.path?.toConnectionMode() ?: ConnectionMode.DIRECT_P2P,
                endpoint = remoteEndpoint,
            )
        return P2PSession(
            sessionId = "p2p_$hostId",
            localEndpoint = "local",
            remoteEndpoint = remoteEndpoint,
        )
    }

    override suspend fun connectViaRelay(hostId: String, relayUrl: String): RelaySession {
        connectionState.value = connectionState.value.copy(mode = ConnectionMode.RELAY)
        val session = relay.connect(hostId, relayUrl)
        connectionState.value = connectionState.value.copy(endpoint = relayUrl)
        return session
    }

    override suspend fun enableTailscale(): Result<Unit> = runCatching {
        val tailscale = tailscaleProbe.status()
        check(tailscale.available) { "Tailscale is not running on this device" }
        connectionState.value =
            connectionState.value.copy(
                mode = ConnectionMode.TAILSCALE,
                endpoint = tailscale.localIp,
            )
        configRepository.updateConfig { config ->
            config.copy(connectivity = config.connectivity.copy(tailscaleEnabled = true))
        }
    }

    override suspend fun enableWireGuard(config: String): Result<Unit> = runCatching {
        connectionState.value = connectionState.value.copy(mode = ConnectionMode.WIREGUARD)
        configRepository.updateConfig { current ->
            current.copy(connectivity = current.connectivity.copy(wireguardEnabled = true))
        }
    }

    private fun ConnectivityPath.toConnectionMode(): ConnectionMode = when (this) {
        ConnectivityPath.MDNS -> ConnectionMode.MDNS_DISCOVERY
        ConnectivityPath.TAILSCALE -> ConnectionMode.TAILSCALE
        ConnectivityPath.WIREGUARD -> ConnectionMode.WIREGUARD
        ConnectivityPath.RELAY -> ConnectionMode.RELAY
        ConnectivityPath.PRECONNECT,
        ConnectivityPath.MANUAL,
        ConnectivityPath.DIRECT_P2P,
        -> ConnectionMode.DIRECT_P2P
    }
}

/** A failed local scan is not a successful scan with zero nearby computers. */
class NearbyDiscoveryException :
    IllegalStateException(
        "Nearby search is unavailable. Check local network access, then try again.",
    )
