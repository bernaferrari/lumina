package com.luminaflex.domain.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.luminaflex.domain.db.LuminaDatabase
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.platform.luminaDbDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

@Singleton(binds = [HostRepository::class])
class SqlDelightHostRepository(
    private val database: LuminaDatabase,
) : HostRepository {
    private val discovered = MutableStateFlow<List<RemoteHost>>(emptyList())
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun observeHosts(): Flow<List<RemoteHost>> = combine(
        database.hostsQueries.selectAll().asFlow().mapToList(luminaDbDispatcher),
        discovered,
    ) { rows, live ->
        val saved = rows.map(::rowToHost)
        mergeHosts(saved, live)
    }

    override suspend fun getHost(id: String): RemoteHost? = withContext(luminaDbDispatcher) {
        database.hostsQueries.selectById(id).executeAsOneOrNull()?.let(::rowToHost)
    }

    override suspend fun upsertHost(host: RemoteHost) {
        withContext(luminaDbDispatcher) {
            database.hostsQueries.upsert(
                id = host.id,
                display_name = host.displayName,
                platform = host.platform.name,
                online = if (host.online) 1L else 0L,
                last_seen = host.lastSeen ?: kotlin.time.Clock.System.now().toString(),
                capabilities_json = json.encodeToString(host.capabilities),
            )
        }
    }

    override suspend fun removeHost(id: String) {
        withContext(luminaDbDispatcher) {
            database.hostsQueries.deleteById(id)
        }
    }

    override suspend fun discoverLocalHosts(): List<RemoteHost> = discovered.value

    override suspend fun publishDiscovered(hosts: List<RemoteHost>) {
        discovered.value = hosts
    }

    private fun rowToHost(row: com.luminaflex.domain.db.Remote_host): RemoteHost =
        RemoteHost(
            id = row.id,
            displayName = row.display_name,
            platform = runCatching { Platform.valueOf(row.platform) }.getOrDefault(Platform.MACOS),
            online = row.online == 1L,
            lastSeen = row.last_seen,
            capabilities = runCatching {
                json.decodeFromString<Capability>(row.capabilities_json)
            }.getOrDefault(Capability()),
        )

    private fun mergeHosts(saved: List<RemoteHost>, live: List<RemoteHost>): List<RemoteHost> {
        val byId = linkedMapOf<String, RemoteHost>()
        for (host in saved) {
            byId[host.id] = host
        }
        for (host in live) {
            val existing = byId[host.id]
            byId[host.id] = if (existing == null) {
                host
            } else {
                host.copy(
                    displayName = existing.displayName.ifBlank { host.displayName },
                    lastSeen = host.lastSeen ?: existing.lastSeen,
                )
            }
        }
        return byId.values.sortedBy { it.displayName.lowercase() }
    }
}