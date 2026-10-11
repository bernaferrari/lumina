package com.lumina.domain.security

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.FileConfigStorage
import com.lumina.domain.repository.PersistentConfigRepository
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConfigSecretsTest {
    @Test
    fun configCredentialFieldsRoundTripThroughSealing() {
        val original =
            LuminaConfig().copy(
                connectivity =
                LuminaConfig().connectivity.copy(
                    relayDevicePassword = "relay-pw",
                    relayDeviceToken = "relay-tok",
                    relayEnrollmentToken = "relay-enrollment",
                    turnCredential = "turn-cred",
                ),
                viewer = LuminaConfig().viewer.copy(relayConnectPassword = "viewer-pw"),
            )
        val sealed = original.sealedForStorage()

        // Persisted form must be sealed ciphertext, never the plaintext.
        assertTrue(SecretCipher.isSealed(sealed.connectivity.relayDevicePassword!!))
        assertTrue(SecretCipher.isSealed(sealed.connectivity.relayDeviceToken!!))
        assertTrue(SecretCipher.isSealed(sealed.connectivity.relayEnrollmentToken!!))
        assertTrue(SecretCipher.isSealed(sealed.connectivity.turnCredential!!))
        assertTrue(SecretCipher.isSealed(sealed.viewer.relayConnectPassword!!))
        assertFalse(sealed.connectivity.turnCredential.contains("turn-cred"))

        // encrypt → store → load → decrypt == original.
        val restored = sealed.unsealedForRuntime()
        assertEquals(original.connectivity.relayDevicePassword, restored.connectivity.relayDevicePassword)
        assertEquals(original.connectivity.relayDeviceToken, restored.connectivity.relayDeviceToken)
        assertEquals(original.connectivity.relayEnrollmentToken, restored.connectivity.relayEnrollmentToken)
        assertEquals(original.connectivity.turnCredential, restored.connectivity.turnCredential)
        assertEquals(original.viewer.relayConnectPassword, restored.viewer.relayConnectPassword)
    }

    @Test
    fun unavailableCipherPreservesStoredConfigUntilBackendReturns() = runBlocking {
        val previousSeal = SecretCipherBackend.seal
        val previousOpen = SecretCipherBackend.open
        val path = Files.createTempFile("lumina-config-retry", ".json")
        try {
            SecretCipherBackend.seal = { it.reversedArray() }
            SecretCipherBackend.open = { it.reversedArray() }
            val writer = PersistentConfigRepository(FileConfigStorage(path.toString()))
            writer.updateConfig { it.copy(connectivity = it.connectivity.copy(relayEnrollmentToken = "operator-token")) }
            val stored = Files.readString(path)
            SecretCipherBackend.open = null
            val reader = PersistentConfigRepository(FileConfigStorage(path.toString()))
            kotlin.test.assertFailsWith<CredentialCipherUnavailable> { reader.getConfig() }
            assertEquals(stored, Files.readString(path), "A valid config must not be quarantined or overwritten")
            SecretCipherBackend.open = { it.reversedArray() }
            assertEquals("operator-token", reader.getConfig().connectivity.relayEnrollmentToken)
        } finally {
            SecretCipherBackend.seal = previousSeal
            SecretCipherBackend.open = previousOpen
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun unsealRejectsPlaintextCredentialFields() {
        val unsealed =
            LuminaConfig().copy(
                connectivity = LuminaConfig().connectivity.copy(turnCredential = "plain-turn-secret"),
            )
        assertNull(unsealed.unsealedForRuntime().connectivity.turnCredential)
    }

    @Test
    fun writeRestrictsConfigFileToOwnerOnly() = runBlocking {
        val tmp = Files.createTempFile("lumina-config", ".json")
        tmp.toFile().deleteOnExit()
        FileConfigStorage(tmp.toString()).write("""{"version":1}""")

        // The config file holds sealed credential blobs; on POSIX it must be 0600.
        val posixView =
            runCatching {
                Files.getFileAttributeView(tmp, PosixFileAttributeView::class.java)
            }.getOrNull()
        if (posixView != null) {
            val perms = Files.getPosixFilePermissions(tmp)
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                perms,
            )
        }
    }

    @Test
    fun persistedConfigRoundTripsSecretsWithoutLeakingPlaintext() = runBlocking {
        val tmp = Files.createTempFile("lumina-config", ".json")
        tmp.toFile().deleteOnExit()
        val path = tmp.toString()

        // Write a TURN credential through the repository (seals at the storage boundary).
        val writer = PersistentConfigRepository(FileConfigStorage(path))
        writer.updateConfig { current ->
            current.copy(
                connectivity = current.connectivity.copy(turnCredential = "super-secret-turn"),
            )
        }

        // The bytes on disk must be ciphertext, not the plaintext credential.
        val onDisk = tmp.toFile().readText()
        assertFalse(onDisk.contains("super-secret-turn"), "plaintext leaked into config file")

        // A fresh repository loading from disk must unseal back to the original.
        val reader = PersistentConfigRepository(FileConfigStorage(path))
        assertEquals("super-secret-turn", reader.getConfig().connectivity.turnCredential)
    }
}
