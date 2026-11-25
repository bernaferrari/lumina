package com.lumina.domain.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.model.Capability
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.platform.luminaDbDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

@Singleton(binds = [HostRepository::class])
class SqlDelightHostRepository(private val database: LuminaDatabase) : HostRepository {
    private val discovered = MutableStateFlow<List<RemoteHost>>(emptyList())
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    override fun observeHosts(): Flow<List<RemoteHost>> = combine(
        database.hostsQueries
            .selectAll()
            .asFlow()
            .mapToList(luminaDbDispatcher),
        discovered,
    ) { rows, live ->
        val saved = rows.mapNotNull { row -> suspendRunCatching { rowToHost(row) }.getOrNull() }
        mergeHosts(saved, live)
    }

    override suspend fun getHost(id: String): RemoteHost? = withContext(luminaDbDispatcher) {
        database.hostsQueries
            .selectById(id)
            .executeAsOneOrNull()
            ?.let(::rowToHost)
    }

    override suspend fun upsertHost(host: RemoteHost) {
        withContext(luminaDbDispatcher) {
            database.hostsQueries.upsert(
                id = host.id,
                display_name = host.displayName,
                platform = host.platform.name,
                online = if (host.presence.isAuthenticatedReachable) 1L else 0L,
                last_seen =
                host.presence.lastVerifiedEpochMs
                    ?.let(kotlin.time.Instant::fromEpochMilliseconds)
                    ?.toString()
                    ?: host.lastSeen
                    ?: kotlin.time.Clock.System.now().toString(),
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

    override suspend fun recordPresence(hostId: String, presence: HostPresence) {
        val live = discovered.value.firstOrNull { it.id == hostId }
        val stored = live ?: withContext(luminaDbDispatcher) {
            database.hostsQueries
                .selectById(hostId)
                .executeAsOneOrNull()
                ?.let(::rowToHost)
        }
        stored?.let { host ->
            val updated = host.copy(online = presence.isReachable, presence = presence)
            discovered.value = discovered.value.map { if (it.id == hostId) updated else it }
            upsertHost(updated)
        }
    }

    private fun rowToHost(row: com.lumina.domain.db.Remote_host): RemoteHost {
        val platform =
            runCatching { Platform.valueOf(row.platform) }.getOrElse {
                LuminaLog.warn(
                    "SqlDelightHostRepository",
                    "Unknown platform '${row.platform}' for host '${row.id}'; defaulting to MACOS.",
                )
                Platform.MACOS
            }
        // Unreadable capabilities are a data-integrity / tampering signal: surface them as an
        // error instead of silently resetting to Capability() defaults (which could mask an
        // e2ee=false downgrade). observeHosts tolerates this per-row; getHost propagates it.
        val capabilities =
            runCatching { json.decodeFromString<Capability>(row.capabilities_json) }
                .getOrElse { error ->
                    LuminaLog.error(
                        "SqlDelightHostRepository",
                        "Unreadable capabilities_json for host '${row.id}'; treating as a connection error.",
                        error,
                    )
                    throw HostCapabilitiesUnreadableException(row.id, error)
                }
        return RemoteHost(
            id = row.id,
            displayName = row.display_name,
            platform = platform,
            // Persisted online flags are historical, not current presence. The
            // old table cannot distinguish its last-seen timestamp from an
            // authenticated verification, so a fresh typed result is required.
            online = false,
            lastSeen = row.last_seen,
            capabilities = capabilities,
            presence = HostPresence.unknown(),
        )
    }

    private fun mergeHosts(saved: List<RemoteHost>, live: List<RemoteHost>): List<RemoteHost> {
        val byId = linkedMapOf<String, RemoteHost>()
        for (host in saved) {
            // Persisted online flags describe a past session, not current presence.
            byId[host.id] = host.copy(online = false)
        }
        for (host in live) {
            val existing = byId[host.id]
            byId[host.id] =
                if (existing == null) {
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
