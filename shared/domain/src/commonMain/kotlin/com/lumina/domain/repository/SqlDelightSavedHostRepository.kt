package com.lumina.domain.repository

import app.cash.sqldelight.coroutines.asFlow
import app.cash.sqldelight.coroutines.mapToList
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.model.Platform
import com.lumina.domain.model.SavedHost
import com.lumina.domain.platform.luminaDbDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.koin.core.annotation.Singleton
import kotlin.time.Clock

@Singleton(binds = [SavedHostRepository::class])
class SqlDelightSavedHostRepository(private val database: LuminaDatabase) : SavedHostRepository {
    override fun observeSavedHosts(): Flow<List<SavedHost>> = database.savedHostsQueries
        .selectAllSavedHosts()
        .asFlow()
        .mapToList(luminaDbDispatcher)
        .map { rows -> rows.mapNotNull { row -> suspendRunCatching { rowToSavedHost(row) }.getOrNull() } }

    override suspend fun getAll(): List<SavedHost> = withContext(luminaDbDispatcher) {
        database.savedHostsQueries
            .selectAllSavedHosts()
            .executeAsList()
            .mapNotNull { suspendRunCatching { rowToSavedHost(it) }.getOrNull() }
    }

    override suspend fun getById(id: String): SavedHost? = withContext(luminaDbDispatcher) {
        database.savedHostsQueries
            .selectSavedHostById(id)
            .executeAsOneOrNull()
            ?.let(::rowToSavedHost)
    }

    override suspend fun getByHostId(hostId: String): SavedHost? = withContext(luminaDbDispatcher) {
        database.savedHostsQueries
            .selectSavedHostByHostId(hostId)
            .executeAsOneOrNull()
            ?.let(::rowToSavedHost)
    }

    override suspend fun upsert(host: SavedHost) {
        withContext(luminaDbDispatcher) {
            database.savedHostsQueries.upsertSavedHost(
                id = host.id,
                host_id = host.hostId,
                display_name = host.displayName,
                platform = host.platform.name,
                last_connected = host.lastConnected,
                notes = host.notes,
                color_hex = host.colorHex,
                icon_emoji = host.iconEmoji,
                updated_at = Clock.System.now().toString(),
            )
        }
    }

    override suspend fun delete(id: String) {
        withContext(luminaDbDispatcher) {
            database.savedHostsQueries.deleteSavedHostById(id)
        }
    }

    override suspend fun deleteByHostId(hostId: String) {
        withContext(luminaDbDispatcher) {
            database.savedHostsQueries.deleteSavedHostByHostId(hostId)
        }
    }

    private fun rowToSavedHost(row: com.lumina.domain.db.Saved_host): SavedHost {
        val platform =
            runCatching { Platform.valueOf(row.platform) }.getOrElse {
                LuminaLog.warn(
                    "SqlDelightSavedHostRepository",
                    "Unknown platform '${row.platform}' for saved host '${row.id}'; defaulting to WEB.",
                )
                Platform.WEB
            }
        return SavedHost(
            id = row.id,
            hostId = row.host_id,
            displayName = row.display_name,
            platform = platform,
            lastConnected = row.last_connected,
            notes = row.notes,
            colorHex = row.color_hex,
            iconEmoji = row.icon_emoji,
        )
    }
}
