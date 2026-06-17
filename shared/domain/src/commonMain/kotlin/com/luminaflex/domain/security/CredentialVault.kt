package com.luminaflex.domain.security

import com.luminaflex.domain.db.LuminaDatabase
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

@OptIn(ExperimentalEncodingApi::class)
class CredentialVault(
    private val database: LuminaDatabase,
) {
    suspend fun saveVncPassword(hostId: String, displayName: String, password: String) {
        val encrypted = obfuscate(password)
        database.credentialsQueries.upsert(
            host_id = hostId,
            display_name = displayName,
            protocol = "VNC",
            password_encrypted = encrypted,
            vnc_password = encrypted,
            updated_at = Clock.System.now().toString(),
        )
    }

    suspend fun vncPassword(hostId: String): String? =
        database.credentialsQueries.selectByHostId(hostId).executeAsOneOrNull()
            ?.vnc_password
            ?.let(::deobfuscate)

    suspend fun remove(hostId: String) {
        database.credentialsQueries.deleteByHostId(hostId)
    }

    private fun obfuscate(value: String): String =
        Base64.encode(value.encodeToByteArray())

    private fun deobfuscate(value: String): String? =
        runCatching { String(Base64.decode(value)) }.getOrNull()
}