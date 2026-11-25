package com.lumina.domain.repository

import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.platform.luminaDbDispatcher
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.ImportedSshKeys
import com.lumina.domain.security.SecretCipher
import kotlinx.coroutines.CancellationException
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

    override suspend fun getProfiles(): List<ConnectionProfile> = readSavedProfiles().profiles

    override suspend fun readSavedProfiles(): SavedProfileRead = withContext(luminaDbDispatcher) {
        val profiles = mutableListOf<ConnectionProfile>()
        val unreadable = mutableListOf<UnreadableSavedProfile>()
        database.connectionProfilesQueries.selectAllProfiles().executeAsList().forEach { row ->
            decodeProfileRow(row) { reason ->
                unreadable += UnreadableSavedProfile(row.id, row.name, reason)
            }?.let(profiles::add)
        }
        SavedProfileRead(profiles, unreadable)
    }

    override suspend fun saveProfile(profile: ConnectionProfile) {
        withContext(luminaDbDispatcher) {
            database.transaction {
                val retiredKey = saveProfileAndRetireOldSshCredential(profile)
                afterCommit { removeUnreferencedKey(retiredKey) }
            }
        }
    }

    override suspend fun resolveSshProfile(profile: ConnectionProfile, vault: CredentialVault): ConnectionProfile =
        withContext(luminaDbDispatcher) {
            database.transactionWithResult {
                val ssh = profile.sshTunnel ?: return@transactionWithResult profile
                val stored = decodeProfileRow(database.connectionProfilesQueries.selectProfileById(profile.id).executeAsOneOrNull())
                val currentSsh = stored?.sshTunnel
                if (currentSsh == null || currentSsh.endpointIdentity() != ssh.endpointIdentity()) {
                    return@transactionWithResult profile.copy(sshTunnel = ssh.copy(password = null))
                }
                currentSsh.password?.takeIf(String::isNotBlank)?.let { password ->
                    vault.storeSshPassword(stored.id, stored.name, password)
                    saveProfileRow(stored.copy(sshTunnel = currentSsh.copy(password = null)))
                }
                profile.copy(sshTunnel = ssh.copy(password = vault.readSshPassword(profile.id)))
            }
        }

    override suspend fun deleteProfile(id: String) {
        withContext(luminaDbDispatcher) {
            database.transaction {
                val row = database.connectionProfilesQueries.selectProfileById(id).executeAsOneOrNull()
                val profile = decodeProfileRow(row)
                val native = profile?.hostId?.let { it.startsWith("rdp://", true) || it.startsWith("vnc://", true) } == true
                if (native) vault.migrateNativePassword(checkNotNull(profile).hostId)
                database.connectionProfilesQueries.deleteProfileById(id)
                vault.removeSshPassword(id)
                vault.removeNativePassword(id)
                if (native &&
                    database.connectionProfilesQueries.selectProfileByHostId(checkNotNull(profile).hostId).executeAsList().isEmpty()
                ) {
                    database.hostsQueries.deleteById(profile.hostId)
                    vault.removeForHost(profile.hostId)
                }
                afterCommit { removeUnreferencedKey(decodeProfileRow(row)?.sshTunnel?.privateKeyPath) }
            }
        }
    }

    override suspend fun saveMachineAtomic(
        profile: ConnectionProfile,
        host: RemoteHost?,
        vncPassword: String?,
        sshPassword: String?,
        rdpPassword: String?,
    ): Unit = withContext(luminaDbDispatcher) {
        database.transactionWithResult {
            afterRollback { removeUnreferencedKey(profile.sshTunnel?.privateKeyPath) }
            val old = decodeProfileRow(database.connectionProfilesQueries.selectProfileById(profile.id).executeAsOneOrNull())
            old?.hostId?.let(vault::migrateNativePassword)
            vault.migrateNativePassword(profile.hostId)
            if (old != null &&
                (
                    old.hostId != profile.hostId ||
                        old.rdpUsername != profile.rdpUsername ||
                        old.rdpDomain != profile.rdpDomain ||
                        old.vncUsername != profile.vncUsername ||
                        old.vncAuthMode != profile.vncAuthMode
                    )
            ) {
                vault.removeNativePassword(profile.id)
            }
            val retiredKey = saveProfileAndRetireOldSshCredential(profile)
            afterCommit { removeUnreferencedKey(retiredKey) }
            host?.let(::upsertHostRow)
            if (vncPassword != null) {
                vault.saveNativePassword(profile, vncPassword, vnc = true)
            }
            if (rdpPassword != null) {
                vault.saveNativePassword(profile, rdpPassword, vnc = false)
            }
            if (sshPassword != null) {
                vault.storeSshPassword(profile.id, profile.name, sshPassword)
            }
        }
    }

    override suspend fun deleteMachineCascade(hostId: String): Unit = withContext(luminaDbDispatcher) {
        database.transactionWithResult {
            val queries = database.connectionProfilesQueries
            val profiles = queries.selectProfileByHostId(hostId).executeAsList()
            val retiredKeys = (profiles + listOfNotNull(queries.selectProfileById(hostId).executeAsOneOrNull()))
                .mapNotNull { decodeProfileRow(it)?.sshTunnel?.privateKeyPath }
                .distinct()
            profiles.forEach { row ->
                database.connectionProfilesQueries.deleteProfileById(row.id)
                vault.removeSshPassword(row.id)
                vault.removeNativePassword(row.id)
            }
            database.connectionProfilesQueries.deleteProfileById(hostId)
            vault.removeNativePassword(hostId)
            database.hostsQueries.deleteById(hostId)
            vault.removeForHost(hostId)
            afterCommit { retiredKeys.forEach(::removeUnreferencedKey) }
        }
    }

    override suspend fun profileForHostId(hostId: String): ConnectionProfile? = withContext(luminaDbDispatcher) {
        // Imports and saved preferences may legitimately have different profile
        // ids for one host. The query orders newest first with a stable id tie.
        val exact = decodeProfileRow(database.connectionProfilesQueries.selectProfileById(hostId).executeAsOneOrNull())
        exact?.takeIf { it.hostId != hostId } ?: database.connectionProfilesQueries.selectProfileByHostId(hostId)
            .executeAsList().firstNotNullOfOrNull(::decodeProfileRow) ?: exact
    }

    fun setActiveSession(session: NegotiatedSession?) {
        activeSession.value = session
    }

    fun updateMetrics(value: StreamMetrics) {
        metrics.value = value
    }

    private fun saveProfileAndRetireOldSshCredential(profile: ConnectionProfile): String? {
        val previous = decodeProfileRow(database.connectionProfilesQueries.selectProfileById(profile.id).executeAsOneOrNull())
        if (previous != null &&
            (previous.sshTunnel?.endpointIdentity() != profile.sshTunnel?.endpointIdentity() || previous.gliff != profile.gliff)
        ) {
            vault.removeSshPassword(profile.id)
        }
        saveProfileRow(profile)
        return previous?.sshTunnel?.privateKeyPath?.takeIf { it != profile.sshTunnel?.privateKeyPath }
    }

    private fun removeUnreferencedKey(reference: String?) {
        if (!ImportedSshKeys.isImported(reference)) return
        if (database.connectionProfilesQueries.selectAllProfiles().executeAsList().none { row ->
                decodeProfileRow(row)?.sshTunnel?.privateKeyPath == reference
            }
        ) {
            ImportedSshKeys.remove(reference)
        }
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

    private fun decodeProfileRow(
        row: com.lumina.domain.db.Connection_profile?,
        report: (SavedProfileFailure) -> Unit = {},
    ): ConnectionProfile? {
        if (row == null) return null
        val stored = try {
            json.decodeFromString<ConnectionProfile>(row.profile_json)
        } catch (_: IllegalArgumentException) {
            report(SavedProfileFailure.InvalidRecord)
            return null
        }
        val sealed = stored.relayRoutingPassword ?: return stored
        val credential = try {
            SecretCipher.decrypt(sealed)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (credential == null) {
            report(SavedProfileFailure.CredentialUnavailable)
            return null
        }
        return stored.copy(relayRoutingPassword = credential)
    }
}

private fun com.lumina.domain.model.SshTunnelConfig.endpointIdentity(): Triple<String, Int, String> =
    Triple(host.trim().removePrefix("[").removeSuffix("]").lowercase(), port, username.trim())
