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
        val encrypted = obfuscate(password)
        database.credentialsQueries.upsert(
            host_id = hostId,
            display_name = displayName,
            protocol = protocol,
            password_encrypted = encrypted,
            vnc_password = if (vnc) encrypted else null,
            updated_at = Clock.System.now().toString(),
        )
    }

    suspend fun password(hostId: String): String? =
        database.credentialsQueries.selectByHostId(hostId).executeAsOneOrNull()
            ?.password_encrypted
            ?.let(::deobfuscate)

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
        runCatching { Base64.decode(value).decodeToString() }.getOrNull()
}