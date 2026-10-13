package com.lumina.domain.repository

import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.platform.luminaDbDispatcher
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.SecretCipher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton
import kotlin.time.Clock

@Singleton(binds = [SessionRepository::class, MachineLifecycleRepository::class])
class SqlDelightSessionRepository(private val database: LuminaDatabase) :
    SessionRepository,
    MachineLifecycleRepository {
    private val activeSession = MutableStateFlow<NegotiatedSession?>(null)
    private val metrics = MutableStateFlow(StreamMetrics())
    private val vault = CredentialVault(database)
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    override fun observeActiveSession(): Flow<NegotiatedSession?> = activeSession

    override fun observeMetrics(): Flow<StreamMetrics> = metrics

    override suspend fun getProfiles(): List<ConnectionProfile> = withContext(luminaDbDispatcher) {
        database.connectionProfilesQueries.selectAllProfiles().executeAsList().mapNotNull(::decodeProfileRow)
    }

    override suspend fun saveProfile(profile: ConnectionProfile) {
        withContext(luminaDbDispatcher) {
            saveProfileRow(profile)
        }
    }

    override suspend fun deleteProfile(id: String) {
        withContext(luminaDbDispatcher) {
            database.connectionProfilesQueries.deleteProfileById(id)
        }
    }

    override suspend fun saveMachineAtomic(
        profile: ConnectionProfile,
        host: RemoteHost?,
        vncPassword: String?,
        sshPassword: String?,
    ): Unit = withContext(luminaDbDispatcher) {
        database.transactionWithResult {
            saveProfileRow(profile)
            host?.let(::upsertHostRow)
            if (vncPassword != null) {
                vault.storeVncPassword(profile.hostId, profile.name, vncPassword)
            }
            if (sshPassword != null) {
                vault.storeSshPassword(profile.hostId, profile.name, sshPassword)
            }
        }
    }

    override suspend fun deleteMachineCascade(hostId: String): Unit = withContext(luminaDbDispatcher) {
        database.transactionWithResult {
            database.connectionProfilesQueries.selectProfileByHostId(hostId).executeAsList().forEach { row ->
                database.connectionProfilesQueries.deleteProfileById(row.id)
            }
            database.connectionProfilesQueries.deleteProfileById(hostId)
            database.hostsQueries.deleteById(hostId)
            vault.removeForHost(hostId)
        }
    }

    override suspend fun profileForHostId(hostId: String): ConnectionProfile? = withContext(luminaDbDispatcher) {
        // Imports and saved preferences may legitimately have different profile
        // ids for one host. The query orders newest first with a stable id tie.
        database.connectionProfilesQueries.selectProfileByHostId(hostId).executeAsList().firstNotNullOfOrNull(::decodeProfileRow)
            ?: decodeProfileRow(database.connectionProfilesQueries.selectProfileById(hostId).executeAsOneOrNull())
    }

    fun setActiveSession(session: NegotiatedSession?) {
        activeSession.value = session
    }

    fun updateMetrics(value: StreamMetrics) {
        metrics.value = value
    }

    private fun saveProfileRow(profile: ConnectionProfile) {
        val stored = profile.copy(
            relayRoutingPassword = profile.relayRoutingPassword?.let {
                if (SecretCipher.isSealed(it)) it else SecretCipher.encrypt(it)
            },
        )
        database.connectionProfilesQueries.upsertProfile(
            id = profile.id,
            name = profile.name,
            host_id = profile.hostId,
            profile_json = json.encodeToString(stored),
            updated_at = Clock.System.now().toString(),
        )
    }

    private fun upsertHostRow(host: RemoteHost) {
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
                ?: Clock.System.now().toString(),
            capabilities_json = json.encodeToString(host.capabilities),
        )
    }

    private fun decodeProfileRow(row: com.lumina.domain.db.Connection_profile?): ConnectionProfile? = row?.let {
        runCatching {
            val stored = json.decodeFromString<ConnectionProfile>(it.profile_json)
            stored.copy(relayRoutingPassword = stored.relayRoutingPassword?.let(SecretCipher::decrypt))
        }
            .onFailure { error ->
                println(
                    "WARN [SqlDelightSessionRepository] Unreadable profile_json for profile " +
                        "'${it.id}'; skipping row. ${error::class.simpleName}: ${error.message}",
                )
            }.getOrNull()
    }
}
