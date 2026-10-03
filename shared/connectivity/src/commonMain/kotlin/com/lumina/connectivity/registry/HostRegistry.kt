package com.lumina.connectivity.registry

import com.lumina.domain.model.Capability
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.TransportType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.annotation.Singleton
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

data class RegisteredHost(
    val id: String,
    val displayName: String,
    val address: String,
    val port: Int,
    val platform: Platform,
    val path: ConnectivityPath,
    val transport: TransportType = TransportType.QUIC,
    val routeState: HostRouteState = HostRouteState.cached(path),
) {
    /**
     * True while this entry is backed only by a bare tailnet peer sighting:
     * network presence, not a verified Lumina endpoint. An authenticated
     * reachability result upgrades the same entry into a usable endpoint.
     */
    val isUnverifiedTailnetCandidate: Boolean
        get() = routeState.presenceSource == PresenceSource.TAILNET_CANDIDATE &&
            routeState.reachability != ReachabilityState.REACHABLE
}

@Singleton
class HostRegistry {
    private val mutex = Mutex()
    private val hosts = mutableMapOf<String, RegisteredHost>()
    private var nearbyRoutes = emptyMap<String, List<RegisteredHost>>()
    private var nearbyObservedAt: TimeMark? = null

    /** A completed native scan, kept separately from the one-row-per-computer address book. */
    suspend fun replaceNearbyRoutes(entries: List<RegisteredHost>) = mutex.withLock {
        nearbyRoutes = entries.filter {
            it.path == ConnectivityPath.MDNS && it.transport == TransportType.QUIC && it.address.isNotBlank()
        }.groupBy { it.id }.mapValues { (_, routes) ->
            routes.distinctBy { it.address to it.port }.take(3)
        }
        nearbyObservedAt = TimeSource.Monotonic.markNow()
    }

    /** Discovery is only a short-lived route hint; authentication still happens at the native dial. */
    suspend fun nearbyRoutesFor(id: String): List<RegisteredHost> = mutex.withLock {
        if (nearbyObservedAt?.elapsedNow()?.let { it < 60.seconds } == true) nearbyRoutes[id].orEmpty() else emptyList()
    }

    suspend fun upsert(host: RegisteredHost) = mutex.withLock {
        hosts[host.id] = mergeExisting(hosts[host.id], host)
    }

    suspend fun upsertAll(entries: List<RegisteredHost>) = mutex.withLock {
        entries.forEach { hosts[it.id] = mergeExisting(hosts[it.id], it) }
    }

    suspend fun remove(id: String) = mutex.withLock {
        nearbyRoutes = nearbyRoutes - id
        hosts.remove(id)
    }

    suspend fun get(id: String): RegisteredHost? = mutex.withLock { hosts[id] }

    suspend fun findByName(name: String): RegisteredHost? = mutex.withLock {
        hosts.values.firstOrNull {
            it.id.equals(name, ignoreCase = true) ||
                it.displayName.equals(name, ignoreCase = true)
        }
    }

    suspend fun snapshot(): List<RegisteredHost> = mutex.withLock { hosts.values.toList() }

    /**
     * Cached endpoints remain useful for connection attempts, but are not presence.
     *
     * [preserveCachedEndpoints] is used only when one of the discovery backends failed.
     * It keeps the address-book surface stable while marking retained entries offline;
     * an exception or an empty source result must never turn stale cache into presence.
     */
    suspend fun toRemoteHosts(
        discoveredIds: Set<String>,
        preserveCachedEndpoints: Boolean = false,
        localAddresses: Set<String> = emptySet(),
    ): List<RemoteHost> = snapshot()
        .filter { it.id in discoveredIds || preserveCachedEndpoints }
        .filterNot { it.path == ConnectivityPath.MDNS && it.address in localAddresses }
        .map { entry ->
            RemoteHost(
                id = entry.id,
                displayName = entry.displayName,
                platform = entry.platform,
                online = entry.routeState.typedPresence.isReachable,
                address = entry.address,
                port = entry.port,
                path = entry.path,
                capabilities = Capability(transport = entry.transport),
                presence = entry.routeState.typedPresence,
            )
        }

    /**
     * Entries absent from a completed discovery snapshot are unknown, not absent and not
     * present. Keep their endpoint while removing the stale presence claim. A backend
     * failure can pass [RecoveryState.RETRY_DISCOVERY] to make the retry actionable.
     */
    suspend fun markUndiscovered(discoveredIds: Set<String>, recovery: RecoveryState = RecoveryState.NONE) = mutex.withLock {
        hosts.keys.toList().forEach { id ->
            val entry = hosts[id] ?: return@forEach
            if (id !in discoveredIds) {
                hosts[id] = entry.copy(
                    routeState = entry.routeState.copy(
                        presenceSource = PresenceSource.NONE,
                        presence = PresenceState.UNKNOWN,
                        recovery = recovery,
                    ),
                )
            }
        }
    }

    suspend fun markDiscoveryFailure(discoveredIds: Set<String>) = markUndiscovered(discoveredIds, recovery = RecoveryState.RETRY_DISCOVERY)

    suspend fun markReachable(id: String, verifiedAtEpochMs: Long, routeKind: HostRouteKind? = null): HostRouteState? {
        require(verifiedAtEpochMs >= 0) { "verifiedAtEpochMs must be non-negative" }
        return updateRouteState(id) { state ->
            state.copy(
                reachability = ReachabilityState.REACHABLE,
                recovery = RecoveryState.NONE,
                lastVerifiedEpochMs = verifiedAtEpochMs,
                routeKind = routeKind ?: state.routeKind,
            )
        }
    }

    suspend fun markReachabilityFailure(id: String, verifiedAtEpochMs: Long, routeKind: HostRouteKind? = null): HostRouteState? {
        require(verifiedAtEpochMs >= 0) { "verifiedAtEpochMs must be non-negative" }
        return updateRouteState(id) { state ->
            state.copy(
                reachability = ReachabilityState.FAILED,
                recovery = RecoveryState.RETRY_ROUTE,
                lastVerifiedEpochMs = verifiedAtEpochMs,
                routeKind = routeKind ?: state.routeKind,
            )
        }
    }

    suspend fun markRecoveryFailure(id: String, verifiedAtEpochMs: Long, routeKind: HostRouteKind? = null): HostRouteState? {
        require(verifiedAtEpochMs >= 0) { "verifiedAtEpochMs must be non-negative" }
        return updateRouteState(id) { state ->
            state.copy(
                reachability = ReachabilityState.FAILED,
                recovery = RecoveryState.FAILED,
                lastVerifiedEpochMs = verifiedAtEpochMs,
                routeKind = routeKind ?: state.routeKind,
            )
        }
    }

    private suspend fun updateRouteState(id: String, transform: (HostRouteState) -> HostRouteState): HostRouteState? = mutex.withLock {
        val existing = hosts[id] ?: return@withLock null
        val next = transform(existing.routeState)
        hosts[id] = existing.copy(routeState = next)
        next
    }

    /**
     * Discovery refreshes only replace discovery evidence. A new sighting must
     * not erase the last authenticated result or its verification time.
     */
    private fun mergeExisting(existing: RegisteredHost?, incoming: RegisteredHost): RegisteredHost {
        if (existing == null) return incoming
        val previous = existing.routeState
        val next = incoming.routeState
        val merged = next.copy(
            reachability = if (next.reachability == ReachabilityState.UNKNOWN) {
                previous.reachability
            } else {
                next.reachability
            },
            lastVerifiedEpochMs = next.lastVerifiedEpochMs ?: previous.lastVerifiedEpochMs,
            recovery = if (next.recovery == RecoveryState.NONE && next.reachability == ReachabilityState.UNKNOWN) {
                previous.recovery
            } else {
                next.recovery
            },
        )
        return incoming.copy(routeState = merged)
    }
}
