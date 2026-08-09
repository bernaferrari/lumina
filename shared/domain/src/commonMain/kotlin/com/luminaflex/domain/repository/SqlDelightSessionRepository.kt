package com.luminaflex.domain.repository

import com.luminaflex.domain.db.LuminaDatabase
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.platform.luminaDbDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

@Singleton(binds = [SessionRepository::class])
class SqlDelightSessionRepository(private val database: LuminaDatabase) : SessionRepository {
    private val activeSession = MutableStateFlow<NegotiatedSession?>(null)
    private val metrics = MutableStateFlow(StreamMetrics())
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    override fun observeActiveSession(): Flow<NegotiatedSession?> = activeSession

    override fun observeMetrics(): Flow<StreamMetrics> = metrics

    override suspend fun getProfiles(): List<ConnectionProfile> = withContext(luminaDbDispatcher) {
        database.connectionProfilesQueries.selectAllProfiles().executeAsList().map { row ->
            json.decodeFromString<ConnectionProfile>(row.profile_json)
        }
    }

    override suspend fun saveProfile(profile: ConnectionProfile) {
        withContext(luminaDbDispatcher) {
            database.connectionProfilesQueries.upsertProfile(
                id = profile.id,
                name = profile.name,
                host_id = profile.hostId,
                profile_json = json.encodeToString(profile),
                updated_at =
                kotlin.time.Clock.System
                    .now()
                    .toString(),
            )
        }
    }

    override suspend fun deleteProfile(id: String) {
        withContext(luminaDbDispatcher) {
            database.connectionProfilesQueries.deleteProfileById(id)
        }
    }

    fun setActiveSession(session: NegotiatedSession?) {
        activeSession.value = session
    }

    fun updateMetrics(value: StreamMetrics) {
        metrics.value = value
    }
}
