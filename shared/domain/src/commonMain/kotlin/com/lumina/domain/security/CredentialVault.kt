package com.lumina.domain.security

import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionProfile
import kotlinx.serialization.json.Json
import kotlin.time.Clock

class CredentialVault(private val database: LuminaDatabase) {
    private fun nativeCredentialId(profileId: String): String = "$profileId#native-desktop"

    fun saveNativePassword(profile: ConnectionProfile, password: String, vnc: Boolean) {
        database.transaction {
            if (matchesNativeAccount(profile, vnc)) {
                savePassword(nativeCredentialId(profile.id), profile.name, if (vnc) "VNC" else "RDP", password, vnc)
            }
        }
    }

    private fun matchesNativeAccount(profile: ConnectionProfile, vnc: Boolean): Boolean {
        val row = database.connectionProfilesQueries.selectProfileById(profile.id).executeAsOneOrNull()
            ?: return profile.id == profile.hostId &&
                (if (vnc) profile.vncUsername.isNullOrBlank() else profile.rdpUsername.isNullOrBlank())
        val saved = runCatching { profileJson.decodeFromString<ConnectionProfile>(row.profile_json) }.getOrNull()
            ?: return false
        return saved.hostId == profile.hostId &&
            if (vnc) {
                saved.vncAuthMode == profile.vncAuthMode && saved.vncUsername.orEmpty() == profile.vncUsername.orEmpty()
            } else {
                saved.rdpUsername.orEmpty() == profile.rdpUsername.orEmpty() && saved.rdpDomain.orEmpty() == profile.rdpDomain.orEmpty()
            }
    }

    fun nativePassword(profile: ConnectionProfile, vnc: Boolean): String? = database.transactionWithResult {
        if (!matchesNativeAccount(profile, vnc)) return@transactionWithResult null
        migrateNativePassword(profile.hostId)
        val row = database.credentialsQueries.selectByHostId(nativeCredentialId(profile.id)).executeAsOneOrNull()
        val expected = if (vnc) "VNC" else "RDP"
        row?.takeIf { it.protocol == expected }?.password_encrypted?.let { SecretCipher.decrypt(it) }
            ?: database.credentialsQueries.selectByHostId(profile.hostId).executeAsOneOrNull()
                ?.takeIf {
                    it.protocol == expected &&
                        profile.id == profile.hostId &&
                        database.connectionProfilesQueries.selectProfileByHostId(profile.hostId).executeAsList().isEmpty()
                }
                ?.password_encrypted?.let { SecretCipher.decrypt(it) }
    }

    internal fun migrateNativePassword(endpoint: String) {
        val queries = database.credentialsQueries
        val legacy = queries.selectByHostId(endpoint).executeAsOneOrNull() ?: return
        if (legacy.protocol != "RDP" && legacy.protocol != "VNC") return
        val profiles = database.connectionProfilesQueries.selectProfileByHostId(endpoint).executeAsList()
        if (profiles.isEmpty()) return
        // A legacy endpoint password cannot identify an account when there are siblings.
        profiles.singleOrNull()?.let { only ->
            val newId = nativeCredentialId(only.id)
            if (queries.selectByHostId(newId).executeAsOneOrNull() == null) {
                queries.upsert(
                    newId,
                    legacy.display_name,
                    legacy.protocol,
                    legacy.password_encrypted,
                    legacy.vnc_password,
                    legacy.updated_at,
                )
            }
        }
        queries.deleteByHostId(endpoint)
    }

    internal fun removeNativePassword(profileId: String) {
        database.credentialsQueries.deleteByHostId(nativeCredentialId(profileId))
    }

    private fun sshCredentialId(hostId: String): String = hostId + SSH_CREDENTIAL_SUFFIX
    private fun sunshineCredentialId(hostId: String): String = hostId + SUNSHINE_CREDENTIAL_SUFFIX

    /** Stores the encrypted Sunshine client identity separately from other host credentials. */
    suspend fun saveSunshineIdentity(hostId: String, displayName: String, identityJson: String) {
        savePassword(sunshineCredentialId(hostId), displayName, "SUNSHINE", identityJson, vnc = false)
    }

    suspend fun saveVncPassword(hostId: String, displayName: String, password: String) {
        savePassword(hostId, displayName, "VNC", password, vnc = true)
    }

    suspend fun saveRelayPassword(hostId: String, displayName: String, password: String) {
        savePassword(hostId, displayName, "RELAY", password, vnc = false)
    }

    fun relayPassword(hostId: String): String? = database.credentialsQueries.selectByHostId(hostId).executeAsOneOrNull()
        ?.takeIf { it.protocol == "RELAY" }
        ?.password_encrypted?.let(SecretCipher::decrypt)

    suspend fun saveRdpPassword(hostId: String, displayName: String, password: String) {
        savePassword(hostId, displayName, "RDP", password, vnc = false)
    }

    suspend fun saveSshPassword(hostId: String, displayName: String, password: String) {
        savePassword(sshCredentialId(hostId), displayName, "SSH", password, vnc = false)
    }

    /**
     * Transaction-body variant of [saveSshPassword]: non-suspending so it can run inside a
     * `database.transactionWithResult { }` block. The caller owns the transaction.
     */
    internal fun storeSshPassword(hostId: String, displayName: String, password: String) {
        savePassword(sshCredentialId(hostId), displayName, "SSH", password, vnc = false)
    }

    private fun savePassword(hostId: String, displayName: String, protocol: String, password: String, vnc: Boolean) {
        val encrypted = SecretCipher.encrypt(password)
        database.credentialsQueries.upsert(
            host_id = hostId,
            display_name = displayName,
            protocol = protocol,
            password_encrypted = encrypted,
            vnc_password = if (vnc) encrypted else null,
            updated_at = Clock.System.now().toString(),
        )
    }

    suspend fun password(hostId: String): String? = readPassword(hostId)

    private fun readPassword(hostId: String): String? {
        val row = database.credentialsQueries.selectByHostId(hostId).executeAsOneOrNull() ?: return null
        return row.password_encrypted?.let { SecretCipher.decrypt(it) }
    }

    suspend fun vncPassword(hostId: String): String? {
        val row = database.credentialsQueries.selectByHostId(hostId).executeAsOneOrNull() ?: return null
        return row.vnc_password?.let { SecretCipher.decrypt(it) }
    }

    suspend fun sshPassword(hostId: String): String? = readSshPassword(hostId)

    internal fun readSshPassword(hostId: String): String? = readPassword(sshCredentialId(hostId))

    suspend fun sunshineIdentity(hostId: String): String? = password(sunshineCredentialId(hostId))

    suspend fun remove(hostId: String) {
        database.credentialsQueries.deleteByHostId(hostId)
    }

    /**
     * Removes every credential row owned by [hostId]: the main row plus the namespaced
     * SSH and Sunshine rows. Use when deleting a machine; [remove] alone leaves the
     * namespaced rows behind. Non-suspending so it can run inside a
     * `database.transactionWithResult { }` block.
     */
    fun removeForHost(hostId: String) {
        database.credentialsQueries.deleteByHostId(hostId)
        database.credentialsQueries.deleteByHostId(sshCredentialId(hostId))
        database.credentialsQueries.deleteByHostId(sunshineCredentialId(hostId))
        removeNativePassword(hostId)
    }

    fun removeSshPassword(hostId: String) {
        database.credentialsQueries.deleteByHostId(sshCredentialId(hostId))
    }

    suspend fun removeSunshineIdentity(hostId: String) {
        remove(sunshineCredentialId(hostId))
    }

    companion object {
        private val profileJson = Json { ignoreUnknownKeys = true }

        /** Credential row suffix namespacing the per-host SSH password (see [saveSshPassword]). */
        const val SSH_CREDENTIAL_SUFFIX = "#ssh"

        /** Credential row suffix namespacing the Sunshine client identity (see [saveSunshineIdentity]). */
        const val SUNSHINE_CREDENTIAL_SUFFIX = "#sunshine"
    }
}
