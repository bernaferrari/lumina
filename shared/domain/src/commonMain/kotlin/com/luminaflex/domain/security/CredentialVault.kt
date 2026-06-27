package com.luminaflex.domain.security

import com.luminaflex.domain.db.Host_credential
import com.luminaflex.domain.db.LuminaDatabase
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

@OptIn(ExperimentalEncodingApi::class)
class CredentialVault(
    private val database: LuminaDatabase,
) {
    suspend fun saveVncPassword(hostId: String, displayName: String, password: String) {
        savePassword(hostId, displayName, "VNC", password, vnc = true)
    }

    suspend fun saveRelayPassword(hostId: String, displayName: String, password: String) {
        savePassword(hostId, displayName, "RELAY", password, vnc = false)
    }

    suspend fun saveRdpPassword(hostId: String, displayName: String, password: String) {
        savePassword(hostId, displayName, "RDP", password, vnc = false)
    }

    private suspend fun savePassword(
        hostId: String,
        displayName: String,
        protocol: String,
        password: String,
        vnc: Boolean,
    ) {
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

    suspend fun password(hostId: String): String? {
        val row = database.credentialsQueries.selectByHostId(hostId).executeAsOneOrNull() ?: return null
        val migrated = migrateRowIfNeeded(hostId, row)
        return migrated.password_encrypted?.let { SecretCipher.decrypt(it) }
    }

    suspend fun vncPassword(hostId: String): String? {
        val row = database.credentialsQueries.selectByHostId(hostId).executeAsOneOrNull() ?: return null
        val migrated = migrateRowIfNeeded(hostId, row)
        return migrated.vnc_password?.let { SecretCipher.decrypt(it) }
    }

    suspend fun remove(hostId: String) {
        database.credentialsQueries.deleteByHostId(hostId)
    }

    /**
     * One-shot migration: any credential still stored as legacy plain Base64 (no
     * [SECRET_CIPHER_PREFIX]) is decoded and re-sealed with [SecretCipher], then
     * persisted back. Already-sealed values are left untouched. Safe to run on every
     * read — it only writes when a value actually changes.
     */
    private suspend fun migrateRowIfNeeded(
        hostId: String,
        row: Host_credential,
    ): Host_credential {
        val newPassword = resealLegacyValue(row.password_encrypted)
        val newVnc = resealLegacyValue(row.vnc_password)
        if (newPassword == row.password_encrypted && newVnc == row.vnc_password) return row
        database.credentialsQueries.upsert(
            host_id = hostId,
            display_name = row.display_name,
            protocol = row.protocol,
            password_encrypted = newPassword,
            vnc_password = newVnc,
            updated_at = row.updated_at,
        )
        return row.copy(password_encrypted = newPassword, vnc_password = newVnc)
    }

    private fun resealLegacyValue(value: String?): String? {
        if (value == null) return null
        if (SecretCipher.isSealed(value)) return value
        // Legacy shape: Base64 of the UTF-8 password. Decode and re-seal in place.
        val plaintext = runCatching { Base64.decode(value).decodeToString() }.getOrNull() ?: return value
        return SecretCipher.encrypt(plaintext)
    }
}
