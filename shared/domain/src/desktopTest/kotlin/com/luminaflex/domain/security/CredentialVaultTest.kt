package com.luminaflex.domain.security

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.luminaflex.domain.db.LuminaDatabase
import kotlinx.coroutines.runBlocking
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class CredentialVaultTest {
    private fun newDatabase(): LuminaDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        return LuminaDatabase(driver)
    }

    @Test
    fun roundTripsVncPasswordThroughStorage() = runBlocking {
        val db = newDatabase()
        val vault = CredentialVault(db)
        vault.saveVncPassword("host-1", "Office Mac", "s3cr3t-vnc")
        assertEquals("s3cr3t-vnc", vault.password("host-1"))
        assertEquals("s3cr3t-vnc", vault.vncPassword("host-1"))
    }

    @Test
    fun roundTripsRelayPasswordAndKeepsVncNull() = runBlocking {
        val db = newDatabase()
        val vault = CredentialVault(db)
        vault.saveRelayPassword("host-2", "Relay box", "relay-pw-!")
        assertEquals("relay-pw-!", vault.password("host-2"))
        assertNull(vault.vncPassword("host-2"))
    }

    @Test
    fun persistedBytesAreNotPlaintextNorBase64OfIt() = runBlocking {
        val db = newDatabase()
        val vault = CredentialVault(db)
        vault.saveVncPassword("host-3", "Box", "plaintext-pw")

        val raw =
            db.credentialsQueries
                .selectByHostId("host-3")
                .executeAsOne()
                .password_encrypted!!
        assertTrue(SecretCipher.isSealed(raw))
        // The on-disk value must not contain the plaintext…
        assertFalse(raw.contains("plaintext-pw"))
        // …nor be the legacy Base64 of it.
        assertNotEquals(SECRET_CIPHER_PREFIX + Base64.encode("plaintext-pw".encodeToByteArray()), raw)
        // And it must still decrypt back to the plaintext.
        assertEquals("plaintext-pw", SecretCipher.decrypt(raw))
    }

    @Test
    fun migratesLegacyBase64RowOnFirstRead() = runBlocking {
        val db = newDatabase()
        // Seed a row in the pre-sealing shape: plain Base64 of the UTF-8 password.
        val legacyPassword = "legacy-vnc-creds"
        val legacyBlob = Base64.encode(legacyPassword.encodeToByteArray())
        db.credentialsQueries.upsert(
            host_id = "legacy-host",
            display_name = "Legacy",
            protocol = "VNC",
            password_encrypted = legacyBlob,
            vnc_password = legacyBlob,
            updated_at = "2024-01-01T00:00:00Z",
        )

        val vault = CredentialVault(db)
        // Reading must transparently return the plaintext…
        assertEquals(legacyPassword, vault.password("legacy-host"))
        // …and re-seal it in place (one-shot migration): the row is now sealed, not Base64.
        val after = db.credentialsQueries.selectByHostId("legacy-host").executeAsOne()
        assertTrue(SecretCipher.isSealed(after.password_encrypted!!))
        assertTrue(SecretCipher.isSealed(after.vnc_password!!))
        assertNotEquals(legacyBlob, after.password_encrypted)
        assertEquals(legacyPassword, SecretCipher.decrypt(after.password_encrypted))
    }

    @Test
    fun returnsNullForMissingHost() = runBlocking {
        val vault = CredentialVault(newDatabase())
        assertNull(vault.password("nope"))
        assertNull(vault.vncPassword("nope"))
    }
}
