package com.lumina.connectivity

import com.lumina.connectivity.discovery.MdnsDiscovery
import com.lumina.connectivity.discovery.VncDiscovery
import com.lumina.connectivity.platform.localIpv4Addresses
import com.lumina.connectivity.platform.platformSupportsMdnsDiscovery
import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.registry.HostRouteState
import com.lumina.connectivity.registry.PresenceSource
import com.lumina.connectivity.registry.RecoveryState
import com.lumina.connectivity.registry.RegisteredHost
import com.lumina.connectivity.relay.RelayClient
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.util.formatHostPort
import com.lumina.connectivity.util.parsePreconnectEntry
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.TransportType
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.annotation.Singleton
import kotlin.concurrent.Volatile

@Singleton(binds = [ConnectivityManager::class])
class DefaultConnectivityManager(
    private val configRepository: ConfigRepository,
    private val mdns: MdnsDiscovery,
    private val vnc: VncDiscovery,
    private val relay: RelayClient,
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val hostRegistry: HostRegistry,
    private val tailscaleProbe: TailscaleProbe,
    private val hostRepository: HostRepository,
) : ConnectivityManager {
    private val connectionState = MutableStateFlow(ConnectionState())

    /**
     * Monotonic scan generation. Starting a scan supersedes every in-flight one:
     * their results are discarded at the next checkpoint instead of blocking the
     * fresh scan behind a whole-scan mutex. A user-initiated rescan therefore
     * never waits for a stale scan to finish.
     */
    @Volatile
    private var scanGeneration: Long = 0

    /** Serializes only the generation bump, never the scan itself. */
    private val scanStartMutex = Mutex()

    override fun observeConnectionState(): Flow<ConnectionState> = connectionState.asStateFlow()

    override suspend fun discoverHosts(forceLocalDiscovery: Boolean, localOnly: Boolean): List<RemoteHost> {
        val scan = scanStartMutex.withLock {
            scanGeneration += 1
            scanGeneration
        }
        fun superseded(): Boolean = scan != scanGeneration

        val config = configRepository.getConfig()
        val connectivity = config.connectivity
        connectionState.value = connectionState.value.copy(mode = ConnectionMode.MDNS_DISCOVERY)

        val discovered = mutableListOf<RegisteredHost>()
        val localScanRequested = (connectivity.mdnsDiscovery || forceLocalDiscovery || localOnly) && platformSupportsMdnsDiscovery
        var discoveryFailed = false
        var localDiscoveryFailed = (forceLocalDiscovery || localOnly) && !platformSupportsMdnsDiscovery

        val relayUrl = connectivity.relayUrl?.trim()?.takeIf { !localOnly && it.isNotEmpty() }

        // The independent backends share no state, so they run concurrently; the
        // results are merged below in the historical order (mDNS, VNC, Tailscale,
        // preconnect, relay) so registry merges and the tailscale-preference sort
        // keep their previous tie-breaking.
        coroutineScope {
            val localScan = localScanRequested
            val mdnsResult = if (localScan) async { runDiscovery { mdns.discover() } } else null
            val vncResult =
                if (localScan) {
                    async { runDiscovery { vnc.discover() } }
                } else {
                    null
                }
            val tailscaleResult =
                if (!localOnly && connectivity.tailscaleEnabled) {
                    async { runDiscovery { tailscaleProbe.status() } }
                } else {
                    null
                }
            val relayResult =
                if (relayUrl != null) {
                    async { runDiscovery { relayDeviceRegistry.listDevices(relayUrl) } }
                } else {
                    null
                }

            if (mdnsResult != null) {
                val localResult = mdnsResult.await()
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
            }
            if (vncResult != null) {
                val vncOutcome = vncResult.await()
                if (vncOutcome.isFailure) {
                    discoveryFailed = true
                } else {
                    vncOutcome.getOrThrow().forEach { host ->
                        discovered +=
                            RegisteredHost(
                                id = host.id,
                                displayName = host.name,
                                address = host.address,
                                port = host.port,
                                platform = host.platform,
                                path = ConnectivityPath.MDNS,
                                transport = TransportType.VNC,
                                routeState = HostRouteState.observed(PresenceSource.MDNS),
                            )
                    }
                }
            }
            if (tailscaleResult != null) {
                val tailscaleOutcome = tailscaleResult.await()
                if (tailscaleOutcome.isFailure) {
                    discoveryFailed = true
                } else {
                    tailscaleOutcome.getOrThrow().peers.forEach { peer ->
                        discovered +=
                            RegisteredHost(
                                id = peer.hostName.ifBlank { peer.id },
                                displayName = peer.hostName.ifBlank { peer.dnsName ?: peer.id },
                                address = peer.tailscaleIp,
                                port = connectivity.defaultQuicPort,
                                platform = Platform.LINUX,
                                path = ConnectivityPath.TAILSCALE,
                                routeState = HostRouteState.observed(
                                    PresenceSource.TAILNET_CANDIDATE,
                                    present = peer.online,
                                ),
                            )
                    }
                }
            }
            if (relayResult != null && relayUrl != null) {
                val relayOutcome = relayResult.await()
                if (relayOutcome.isFailure) {
                    discoveryFailed = true
                } else {
                    relayOutcome.getOrThrow().forEach { device ->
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
                        if (device.pinned && !superseded()) {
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
        }

        connectivity.preconnectHosts.takeUnless { localOnly }.orEmpty()
            .mapNotNull { parsePreconnectEntry(it, connectivity.defaultQuicPort) }
            .distinctBy { it.id }
            .forEach { entry ->
                val saved = hostRepository.getHost(entry.id)
                discovered +=
                    RegisteredHost(
                        id = entry.id,
                        displayName = saved?.displayName ?: entry.displayName,
                        address = entry.host,
                        port = entry.port,
                        platform = saved?.platform ?: Platform.LINUX,
                        path = ConnectivityPath.PRECONNECT,
                        routeState = HostRouteState.cached(ConnectivityPath.PRECONNECT),
                    )
            }

        if (connectivity.preferTailscaleOverLan && connectivity.tailscaleEnabled) {
            discovered.sortBy { if (it.path == ConnectivityPath.TAILSCALE) 0 else 1 }
        }

        // A superseded scan stops here: every remaining step mutates shared state,
        // and the newer scan owns that state now.
        if (superseded()) return emptyList()

        // Match actual interface addresses, never names (two computers can share a name).
        // Re-read per scan so switching networks does not hide an unrelated endpoint.
        val localAddresses = localIpv4Addresses()
        val available = discovered.filterNot {
            it.path == ConnectivityPath.MDNS && it.address in localAddresses
        }
        if (localScanRequested) {
            // A failed scan clears nearby hints without erasing saved endpoints.
            // Do this before deduplication: all interfaces belong to one computer.
            hostRegistry.replaceNearbyRoutes(available.filter { it.path == ConnectivityPath.MDNS })
        }
        val current = available.distinctBy { it.id }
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

        if (superseded()) return emptyList()
        val hosts = hostRegistry.toRemoteHosts(
            discoveredIds = current.map { it.id }.toSet(),
            preserveCachedEndpoints = discoveryFailed || localOnly,
            localAddresses = localAddresses,
        )
        // A failed backend is not an authoritative empty result. Publish the retained
        // cache with its presence claims cleared so a transient outage cannot erase saved
        // hosts or leave stale entries looking online.
        hostRepository.publishDiscovered(hosts)
        if (superseded()) return emptyList()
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
     * Resolves the target endpoint for a P2P session. QUIC is opened by the engine's protocol layer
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

    override suspend fun enableTailscale(): Result<Unit> = suspendRunCatching {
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

    override suspend fun enableWireGuard(config: String): Result<Unit> = suspendRunCatching {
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
