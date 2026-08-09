package com.luminaflex.domain.security

import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.repository.FileConfigStorage
import com.luminaflex.domain.repository.PersistentConfigRepository
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
                    turnCredential = "turn-cred",
                ),
                viewer = LuminaConfig().viewer.copy(relayConnectPassword = "viewer-pw"),
            )
        val sealed = original.sealedForStorage()

        // Persisted form must be sealed ciphertext, never the plaintext.
        assertTrue(SecretCipher.isSealed(sealed.connectivity.relayDevicePassword!!))
        assertTrue(SecretCipher.isSealed(sealed.connectivity.relayDeviceToken!!))
        assertTrue(SecretCipher.isSealed(sealed.connectivity.turnCredential!!))
        assertTrue(SecretCipher.isSealed(sealed.viewer.relayConnectPassword!!))
        assertFalse(sealed.connectivity.turnCredential.contains("turn-cred"))

        // encrypt → store → load → decrypt == original.
        val restored = sealed.unsealedForRuntime()
        assertEquals(original.connectivity.relayDevicePassword, restored.connectivity.relayDevicePassword)
        assertEquals(original.connectivity.relayDeviceToken, restored.connectivity.relayDeviceToken)
        assertEquals(original.connectivity.turnCredential, restored.connectivity.turnCredential)
        assertEquals(original.viewer.relayConnectPassword, restored.viewer.relayConnectPassword)
    }

    @Test
    fun unsealPassesLegacyPlaintextThroughThenSealsOnWrite() {
        // Pre-sealing config held plaintext; loading must keep it usable unchanged…
        val legacy =
            LuminaConfig().copy(
                connectivity = LuminaConfig().connectivity.copy(turnCredential = "plain-turn-secret"),
            )
        assertEquals("plain-turn-secret", legacy.unsealedForRuntime().connectivity.turnCredential)
        // …and the next write seals it in place (one-shot config migration).
        val stored = legacy.sealedForStorage()
        assertTrue(SecretCipher.isSealed(stored.connectivity.turnCredential!!))
        assertEquals("plain-turn-secret", SecretCipher.decrypt(stored.connectivity.turnCredential))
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
