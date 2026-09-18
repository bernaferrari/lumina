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

    // Cached endpoints remain useful for connection attempts, but are not presence.
    suspend fun toRemoteHosts(discoveredIds: Set<String>): List<RemoteHost> = snapshot().filter { it.id in discoveredIds }.map { entry ->
        RemoteHost(
            id = entry.id,
            displayName = entry.displayName,
            platform = entry.platform,
            online = entry.path != ConnectivityPath.PRECONNECT,
            address = entry.address,
            port = entry.port,
            path = entry.path,
            capabilities = Capability(transport = entry.transport),
        )
    }
}
