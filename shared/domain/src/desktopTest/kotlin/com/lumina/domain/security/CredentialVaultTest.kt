package com.lumina.domain.security

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.domain.db.LuminaDatabase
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
    fun sshPasswordIsEncryptedAndDoesNotReplaceProtocolPassword() = runBlocking {
        val db = newDatabase()
        val vault = CredentialVault(db)
        vault.saveRdpPassword("rdp://pc:3389", "Office PC", "rdp-secret")
        vault.saveSshPassword("rdp://pc:3389", "Office PC", "ssh-secret")

        assertEquals("rdp-secret", vault.password("rdp://pc:3389"))
        assertEquals("ssh-secret", vault.sshPassword("rdp://pc:3389"))
        val raw = db.credentialsQueries.selectByHostId("rdp://pc:3389#ssh").executeAsOne().password_encrypted!!
        assertTrue(SecretCipher.isSealed(raw))
        assertFalse(raw.contains("ssh-secret"))
    }

    @Test
    fun sunshineIdentityIsEncryptedNamespacedAndRemovable() = runBlocking {
        val db = newDatabase()
        val vault = CredentialVault(db)
        val identity = "{\"device_name\":\"Lumina phone\",\"key\":\"private\"}"

        vault.saveVncPassword("host-4", "Omarchy", "vnc-secret")
        vault.saveSunshineIdentity("host-4", "Omarchy", identity)

        assertEquals(identity, vault.sunshineIdentity("host-4"))
        assertEquals("vnc-secret", vault.password("host-4"))
        val raw = db.credentialsQueries.selectByHostId("host-4#sunshine").executeAsOne().password_encrypted!!
        assertTrue(SecretCipher.isSealed(raw))
        assertFalse(raw.contains(identity))

        vault.removeSunshineIdentity("host-4")
        assertNull(vault.sunshineIdentity("host-4"))
        assertEquals("vnc-secret", vault.password("host-4"))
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
    fun rejectsUnsealedBase64Row() = runBlocking {
        val db = newDatabase()
        val unsealedBlob = Base64.encode("unsealed-vnc-creds".encodeToByteArray())
        db.credentialsQueries.upsert(
            host_id = "unsealed-host",
            display_name = "Unsealed",
            protocol = "VNC",
            password_encrypted = unsealedBlob,
            vnc_password = unsealedBlob,
            updated_at = "2024-01-01T00:00:00Z",
        )

        val vault = CredentialVault(db)
        assertNull(vault.password("unsealed-host"))
        assertNull(vault.vncPassword("unsealed-host"))
        val after = db.credentialsQueries.selectByHostId("unsealed-host").executeAsOne()
        assertEquals(unsealedBlob, after.password_encrypted)
        assertEquals(unsealedBlob, after.vnc_password)
    }

    @Test
    fun returnsNullForMissingHost() = runBlocking {
        val vault = CredentialVault(newDatabase())
        assertNull(vault.password("nope"))
        assertNull(vault.vncPassword("nope"))
    }

    @Test
    fun removeClearsVncAndRdpPasswordButKeepsSshNamespacedRow() = runBlocking {
        val vault = CredentialVault(newDatabase())
        vault.saveVncPassword("host-1", "Office Mac", "vnc-pass")
        vault.saveSshPassword("host-1", "Office Mac", "ssh-pass")

        // deleteVncMachine/deleteRdpMachine call both remove() and removeSshPassword().
        vault.remove("host-1")
        assertNull(vault.password("host-1"))
        assertNull(vault.vncPassword("host-1"))
        // The SSH row lives under "host-1#ssh"; remove(hostId) alone must not touch it.
        assertEquals("ssh-pass", vault.sshPassword("host-1"))

        vault.removeSshPassword("host-1")
        assertNull(vault.sshPassword("host-1"))
    }

    @Test
    fun removalsAreScopedToHostAndLeaveOtherRowsIntact() = runBlocking {
        val vault = CredentialVault(newDatabase())
        vault.saveVncPassword("host-1", "Office Mac", "vnc-pass-1")
        vault.saveSshPassword("host-1", "Office Mac", "ssh-pass-1")
        vault.saveVncPassword("host-2", "Laptop", "vnc-pass-2")

        vault.remove("host-1")
        vault.removeSshPassword("host-1")

        assertNull(vault.password("host-1"))
        assertNull(vault.sshPassword("host-1"))
        assertEquals("vnc-pass-2", vault.password("host-2"))
        assertEquals("vnc-pass-2", vault.vncPassword("host-2"))
    }

    @Test
    fun removeForHostClearsMainSshAndSunshineRows() = runBlocking {
        val db = newDatabase()
        val vault = CredentialVault(db)
        vault.saveVncPassword("host-9", "Office Mac", "vnc-pass")
        vault.saveSshPassword("host-9", "Office Mac", "ssh-pass")
        vault.saveSunshineIdentity("host-9", "Omarchy", "{\"device_name\":\"phone\",\"key\":\"private\"}")

        vault.removeForHost("host-9")

        assertNull(vault.password("host-9"))
        assertNull(vault.vncPassword("host-9"))
        assertNull(vault.sshPassword("host-9"))
        assertNull(vault.sunshineIdentity("host-9"))
        assertNull(db.credentialsQueries.selectByHostId("host-9").executeAsOneOrNull())
        assertNull(db.credentialsQueries.selectByHostId("host-9#ssh").executeAsOneOrNull())
        assertNull(db.credentialsQueries.selectByHostId("host-9#sunshine").executeAsOneOrNull())
    }

    @Test
    fun removeForHostLeavesOtherHostRowsIntact() = runBlocking {
        val vault = CredentialVault(newDatabase())
        vault.saveVncPassword("host-9", "Office Mac", "vnc-pass")
        vault.saveSshPassword("host-2", "Laptop", "ssh-pass-2")
        vault.saveSunshineIdentity("host-3", "Studio", "{\"key\":\"private\"}")

        vault.removeForHost("host-9")

        assertNull(vault.password("host-9"))
        assertEquals("ssh-pass-2", vault.sshPassword("host-2"))
        assertEquals("{\"key\":\"private\"}", vault.sunshineIdentity("host-3"))
    }
}
