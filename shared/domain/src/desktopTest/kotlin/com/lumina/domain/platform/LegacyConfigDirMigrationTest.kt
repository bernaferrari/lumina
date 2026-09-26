package com.lumina.domain.platform

import com.lumina.domain.security.SECRET_CIPHER_PREFIX
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Covers the one-time `~/.luminaflex` → `~/.lumina` desktop migration for the
 * LuminaFlex → Lumina rename: legacy installs must open (their sealed vault
 * still decrypts once the random key file moves with the database) and the
 * migration must never destroy data.
 */
@OptIn(ExperimentalEncodingApi::class)
class LegacyConfigDirMigrationTest {
    private class Roots(val root: Path) {
        val legacy: Path = root.resolve(".luminaflex")
        val current: Path = root.resolve(".lumina")

        fun cleanup() {
            Files.walk(root).sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
        }
    }

    private fun roots(): Roots {
        val root = Files.createTempDirectory("lumina-migration")
        return Roots(root)
    }

    private fun writeFile(dir: Path, name: String, content: ByteArray) {
        Files.write(dir.resolve(name), content)
    }

    @Test
    fun movesEveryLegacyFileWhenCurrentDirectoryIsAbsent() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            writeFile(roots.legacy, "config.json", "{}".encodeToByteArray())
            writeFile(roots.legacy, "config.json.trusted-devices", "[]".encodeToByteArray())
            writeFile(roots.legacy, "lumina.db", ByteArray(64) { it.toByte() })
            writeFile(roots.legacy, "lumina.db-wal", ByteArray(16) { 7 })
            writeFile(roots.legacy, "credential.key", ByteArray(32) { 9 })

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            for (
            name in
            listOf(
                "config.json",
                "config.json.trusted-devices",
                "lumina.db",
                "lumina.db-wal",
                "credential.key",
            )
            ) {
                assertTrue(Files.isRegularFile(roots.current.resolve(name)), "$name must exist in the current dir")
            }
            assertEquals(ByteArray(32) { 9 }.toList(), Files.readAllBytes(roots.current.resolve("credential.key")).toList())
            assertFalse(Files.exists(roots.legacy), "emptied legacy dir is removed")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun wholeDirectoryRenameCarriesSubdirectories() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy.resolve("incoming"))
            writeFile(roots.legacy.resolve("incoming"), "part.dat", "file-transfer".encodeToByteArray())

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertEquals(
                "file-transfer",
                Files.readString(roots.current.resolve("incoming").resolve("part.dat")),
            )
            assertFalse(Files.exists(roots.legacy))
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun perFileMigrationSkipsConflictsAndRecursesIntoDirectories() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            Files.createDirectories(roots.legacy.resolve("incoming").resolve("sub"))
            writeFile(roots.legacy, "credential.key", "old-key".encodeToByteArray())
            writeFile(roots.legacy, "config.json", "{}".encodeToByteArray())
            writeFile(roots.legacy.resolve("incoming"), "a.txt", "a".encodeToByteArray())
            writeFile(roots.legacy.resolve("incoming").resolve("sub"), "b.dat", "b".encodeToByteArray())
            // The current dir already exists with its own key (e.g. the app ran
            // once before this migration shipped): it must win, never be clobbered.
            Files.createDirectories(roots.current)
            writeFile(roots.current, "credential.key", "new-key".encodeToByteArray())

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertEquals("new-key", Files.readString(roots.current.resolve("credential.key")))
            assertEquals("old-key", Files.readString(roots.legacy.resolve("credential.key")))
            assertEquals("{}", Files.readString(roots.current.resolve("config.json")))
            assertEquals("a", Files.readString(roots.current.resolve("incoming").resolve("a.txt")))
            assertEquals("b", Files.readString(roots.current.resolve("incoming").resolve("sub").resolve("b.dat")))
            assertTrue(Files.exists(roots.legacy), "legacy dir survives while a conflicting key remains")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun failedMoveLeavesLegacyFileForRetry() {
        val roots = roots()
        var restricted = false
        try {
            Files.createDirectories(roots.legacy)
            writeFile(roots.legacy, "config.json", "{}".encodeToByteArray())
            Files.createDirectories(roots.current)
            val original = runCatching { Files.getPosixFilePermissions(roots.legacy) }.getOrNull()
            if (original != null) {
                restricted = true
                // Without write permission on the legacy dir, moving a child fails.
                Files.setPosixFilePermissions(
                    roots.legacy,
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
                )
            }

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertTrue(
                Files.isRegularFile(roots.legacy.resolve("config.json")),
                "a file that failed to move stays in the legacy dir for the next launch",
            )
        } finally {
            if (restricted) {
                runCatching {
                    Files.setPosixFilePermissions(
                        roots.legacy,
                        setOf(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE,
                        ),
                    )
                }
            }
            roots.cleanup()
        }
    }

    @Test
    fun isANoopWithoutALegacyDirectory() {
        val roots = roots()
        try {
            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertFalse(Files.exists(roots.current), "nothing is created when there is nothing to migrate")
        } finally {
            roots.cleanup()
        }
    }

    /**
     * End-to-end rename compatibility: a credential sealed by a pre-rename
     * install (random key + AES-GCM record in the `SecretCipher` layout)
     * decrypts after the migration, because the random key file moved with the
     * data — no key-derivation fallback is involved.
     */
    @Test
    fun migratedKeyFileUnsealsLegacySealedCredential() {
        val roots = roots()
        try {
            val legacyKey = ByteArray(32).also(SecureRandom()::nextBytes)
            Files.createDirectories(roots.legacy)
            writeFile(roots.legacy, "credential.key", legacyKey)
            val plaintext = "relay-p@ssw0rd!Rotate/9"
            val iv = ByteArray(12).also(SecureRandom()::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(legacyKey, "AES"), GCMParameterSpec(128, iv))
            val sealedRecord =
                SECRET_CIPHER_PREFIX + Base64.encode(iv + cipher.doFinal(plaintext.encodeToByteArray()))

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            val migratedKey = Files.readAllBytes(roots.current.resolve("credential.key"))
            val blob = Base64.decode(sealedRecord.removePrefix(SECRET_CIPHER_PREFIX))
            val opener = Cipher.getInstance("AES/GCM/NoPadding")
            opener.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(migratedKey, "AES"),
                GCMParameterSpec(128, blob.copyOfRange(0, 12)),
            )
            assertEquals(
                plaintext,
                opener.doFinal(blob.copyOfRange(12, blob.size)).decodeToString(),
                "the legacy install's sealed credential must open with the migrated key",
            )
        } finally {
            roots.cleanup()
        }
    }
}
