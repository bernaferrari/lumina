package com.luminaflex.connectivity.registry

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.annotation.Singleton

data class RegisteredHost(
    val id: String,
    val displayName: String,
    val address: String,
    val port: Int,
    val platform: Platform,
    val path: ConnectivityPath,
    val transport: TransportType = TransportType.QUIC,
    val routeState: HostRouteState = HostRouteState.cached(path),
)

@Singleton
class HostRegistry {
    private val mutex = Mutex()
    private val hosts = mutableMapOf<String, RegisteredHost>()

    suspend fun upsert(host: RegisteredHost) = mutex.withLock {
        hosts[host.id] = host
    }

    suspend fun upsertAll(entries: List<RegisteredHost>) = mutex.withLock {
        entries.forEach { hosts[it.id] = it }
    }

    suspend fun remove(id: String) = mutex.withLock { hosts.remove(id) }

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
    ): List<RemoteHost> = snapshot()
        .filter { it.id in discoveredIds || preserveCachedEndpoints }
        .map { entry ->
            RemoteHost(
                id = entry.id,
                displayName = entry.displayName,
                platform = entry.platform,
                online = entry.id in discoveredIds && entry.routeState.isAuthoritativelyPresent,
                address = entry.address,
                port = entry.port,
                path = entry.path,
                capabilities = Capability(transport = entry.transport),
            )
        }

    /**
     * Entries absent from a completed discovery snapshot are unknown, not absent and not
     * present. Keep their endpoint while removing the stale presence claim. A backend
     * failure can pass [RecoveryState.RETRY_DISCOVERY] to make the retry actionable.
     */
    suspend fun markUndiscovered(
        discoveredIds: Set<String>,
        recovery: RecoveryState = RecoveryState.NONE,
    ) = mutex.withLock {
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

    suspend fun markDiscoveryFailure(discoveredIds: Set<String>) =
        markUndiscovered(discoveredIds, recovery = RecoveryState.RETRY_DISCOVERY)

    suspend fun markReachable(id: String): HostRouteState? = updateRouteState(id) { state ->
        state.copy(
            reachability = ReachabilityState.REACHABLE,
            recovery = RecoveryState.NONE,
        )
    }

    suspend fun markReachabilityFailure(id: String): HostRouteState? = updateRouteState(id) { state ->
        state.copy(
            reachability = ReachabilityState.FAILED,
            recovery = RecoveryState.RETRY_ROUTE,
        )
    }

    suspend fun markRecoveryFailure(id: String): HostRouteState? = updateRouteState(id) { state ->
        state.copy(
            reachability = ReachabilityState.FAILED,
            recovery = RecoveryState.FAILED,
        )
    }

    private suspend fun updateRouteState(id: String, transform: (HostRouteState) -> HostRouteState): HostRouteState? =
        mutex.withLock {
            val existing = hosts[id] ?: return@withLock null
            val next = transform(existing.routeState)
            hosts[id] = existing.copy(routeState = next)
            next
        }
}
