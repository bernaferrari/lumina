package com.lumina.domain.platform

import com.lumina.domain.security.SECRET_CIPHER_PREFIX
import java.io.IOException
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
 * still decrypts once the random key file moves with the database), the
 * migration must never destroy data, and the encryption cohort (key + database
 * sidecars + sealed config) must never be split across the two directories —
 * not by a conflict, a partial failure, or an interrupted run.
 */
@OptIn(ExperimentalEncodingApi::class)
class LegacyConfigDirMigrationTest {
    private val journalName = ".lumina-migration-journal"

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

    private fun writeFile(dir: Path, name: String, content: String) {
        Files.write(dir.resolve(name), content.toByteArray())
    }

    private val cohortNames = listOf(
        "credential.key",
        "lumina.db",
        "lumina.db-wal",
        "lumina.db-shm",
        "config.json",
        "config.json.trusted-devices",
    )

    private fun writeFullCohort(dir: Path, key: ByteArray = ByteArray(32) { 9 }) {
        writeFile(dir, "credential.key", key)
        writeFile(dir, "lumina.db", ByteArray(64) { it.toByte() })
        writeFile(dir, "lumina.db-wal", ByteArray(16) { 7 })
        writeFile(dir, "lumina.db-shm", ByteArray(8) { 3 })
        writeFile(dir, "config.json", """{"sealed":"lfc1:legacy"}""")
        writeFile(dir, "config.json.trusted-devices", "[]")
    }

    private fun assertCohortIntact(dir: Path, key: ByteArray = ByteArray(32) { 9 }) {
        for (name in cohortNames) {
            assertTrue(Files.isRegularFile(dir.resolve(name)), "$name must exist in $dir")
        }
        assertEquals(key.toList(), Files.readAllBytes(dir.resolve("credential.key")).toList())
    }

    @Test
    fun movesEveryLegacyFileWhenCurrentDirectoryIsAbsent() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            writeFullCohort(roots.legacy)

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertCohortIntact(roots.current)
            assertFalse(Files.exists(roots.legacy), "emptied legacy dir is removed")
            assertFalse(Files.exists(roots.current.resolve(journalName)), "completed migration leaves no journal")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun wholeDirectoryRenameCarriesSubdirectories() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy.resolve("incoming"))
            writeFile(roots.legacy.resolve("incoming"), "part.dat", "file-transfer")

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
    fun conflictingDestinationKeyRefusesTheWholeCohortButMigratesOtherFiles() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            Files.createDirectories(roots.legacy.resolve("incoming"))
            writeFullCohort(roots.legacy)
            writeFile(roots.legacy.resolve("incoming"), "part.dat", "file-transfer")
            // This installation already initialized its own key: it must win,
            // and the old vault/config must not move without their key.
            Files.createDirectories(roots.current)
            writeFile(roots.current, "credential.key", "a-freshly-generated-key")

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertEquals(
                "a-freshly-generated-key",
                Files.readString(roots.current.resolve("credential.key")),
                "the destination's own key is never clobbered",
            )
            for (name in cohortNames) {
                if (name == "credential.key") continue
                assertFalse(Files.exists(roots.current.resolve(name)), "$name must not move while the keys differ")
                assertTrue(Files.isRegularFile(roots.legacy.resolve(name)), "$name stays in the legacy dir")
            }
            assertEquals(
                "file-transfer",
                Files.readString(roots.current.resolve("incoming").resolve("part.dat")),
                "non-cohort files still migrate",
            )
            val journal = Files.readString(roots.current.resolve(journalName))
            assertTrue(journal.contains("refused"), "the journal notes the refusal: <$journal>")
            assertTrue(journal.contains("as a unit"), "the guidance demands unit recovery: <$journal>")
            assertFalse(journal.contains("copying the old key"), "the guidance never suggests copying the key in: <$journal>")
            assertTrue(Files.exists(roots.legacy), "legacy dir survives the refusal")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun conflictingDestinationDatabaseRefusesTheWholeCohort() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            writeFullCohort(roots.legacy)
            // An initialized destination vault with no key of its own: moving
            // the legacy key here would pair it with a database it cannot decrypt.
            Files.createDirectories(roots.current)
            writeFile(roots.current, "lumina.db", ByteArray(48) { (it * 3).toByte() })

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertEquals(48, Files.readAllBytes(roots.current.resolve("lumina.db")).size, "destination DB untouched")
            assertFalse(Files.exists(roots.current.resolve("credential.key")), "legacy key did not move")
            assertFalse(Files.exists(roots.current.resolve("config.json")), "legacy config did not move")
            assertTrue(Files.isRegularFile(roots.legacy.resolve("credential.key")), "legacy key stays behind")
            assertTrue(Files.isRegularFile(roots.legacy.resolve("lumina.db")), "legacy DB stays behind")
            assertTrue(Files.isRegularFile(roots.legacy.resolve("config.json")), "legacy config stays behind")
            val journal = Files.readString(roots.current.resolve(journalName))
            assertTrue(journal.contains("refused"), "the journal notes the refusal: <$journal>")
            assertTrue(journal.contains("as a unit"), "the guidance demands unit recovery: <$journal>")
            assertFalse(journal.contains("copying the old key"), "the guidance never suggests copying the key in: <$journal>")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun partialCohortFailureRollsBackEveryMovedMember() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            writeFullCohort(roots.legacy)
            Files.createDirectories(roots.current)
            // credential.key moves, then lumina.db fails: the cohort must
            // return to the origin so neither side keeps half of it.
            val failingMover: (Path, Path) -> Unit = { source: Path, target: Path ->
                if (source.fileName.toString() == "lumina.db") {
                    throw IOException("simulated failure moving the database")
                } else {
                    Files.move(source, target)
                }
            }

            migrateLegacyConfigDirectory(roots.legacy, roots.current, cohortMover = failingMover)

            assertCohortIntact(roots.legacy)
            for (name in cohortNames) {
                assertFalse(Files.exists(roots.current.resolve(name)), "$name must not stay at the destination")
            }
            assertFalse(Files.exists(roots.current.resolve(journalName)), "a fully rolled-back cohort leaves no journal")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun interruptedRunPreSeededJournalResumesDeterministically() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            Files.createDirectories(roots.current)
            // A previous launch died mid-cohort: the key and config already
            // moved (and are journaled), the database did not.
            writeFile(roots.legacy, "lumina.db", ByteArray(64) { it.toByte() })
            writeFile(roots.legacy, "lumina.db-wal", ByteArray(16) { 7 })
            writeFile(roots.legacy, "lumina.db-shm", ByteArray(8) { 3 })
            writeFile(roots.legacy, "config.json.trusted-devices", "[]")
            writeFile(roots.current, "credential.key", ByteArray(32) { 9 })
            writeFile(roots.current, "config.json", "{}")
            writeFile(roots.current, journalName, "moved credential.key\nmoved config.json\n")

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            // The journaled members roll back and the same run retries the
            // whole cohort against the restored origin: one whole cohort, no journal.
            assertCohortIntact(roots.current)
            assertFalse(Files.exists(roots.current.resolve(journalName)), "the resumed run leaves no journal")
            for (name in cohortNames) {
                assertFalse(Files.exists(roots.legacy.resolve(name)), "$name left the legacy dir")
            }
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun repeatedLaunchIsIdempotent() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            writeFullCohort(roots.legacy)

            migrateLegacyConfigDirectory(roots.legacy, roots.current)
            val keyAfterFirst = Files.readAllBytes(roots.current.resolve("credential.key"))

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertCohortIntact(roots.current)
            assertEquals(
                keyAfterFirst.toList(),
                Files.readAllBytes(roots.current.resolve("credential.key")).toList(),
                "the second launch does not touch the migrated cohort",
            )
            assertFalse(Files.exists(roots.current.resolve(journalName)))
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun identicalDestinationKeyLetsTheRestOfTheCohortArrive() {
        val roots = roots()
        try {
            val key = ByteArray(32) { 21 }
            Files.createDirectories(roots.legacy)
            writeFullCohort(roots.legacy, key = key)
            // The same key is already in place (e.g. copied by hand): the
            // remainder of the cohort completes around it.
            Files.createDirectories(roots.current)
            writeFile(roots.current, "credential.key", key)

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertCohortIntact(roots.current, key = key)
            assertFalse(Files.exists(roots.legacy.resolve("lumina.db")), "database migrated")
            assertFalse(Files.exists(roots.current.resolve(journalName)))
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun emptyDestinationDatabasePlaceholderIsReplacedByTheRealCohort() {
        val roots = roots()
        try {
            Files.createDirectories(roots.legacy)
            writeFullCohort(roots.legacy)
            // A crashed first run left a zero-byte database: contentless, so
            // it is not treated as this installation's own vault.
            Files.createDirectories(roots.current)
            Files.createFile(roots.current.resolve("lumina.db"))

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertCohortIntact(roots.current)
            assertEquals(64, Files.readAllBytes(roots.current.resolve("lumina.db")).size)
            assertFalse(Files.exists(roots.legacy.resolve("lumina.db")), "real database migrated")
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
            writeFile(roots.legacy, "notes.txt", "a non-cohort file")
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
                Files.isRegularFile(roots.legacy.resolve("notes.txt")),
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
