package com.lumina.domain.platform

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * One-time desktop migration for the LuminaFlex → Lumina rename.
 *
 * Pre-rename installs kept every persisted artifact under `~/.luminaflex`:
 * `config.json`, `config.json.trusted-devices`, `lumina.db` (plus SQLite
 * sidecars), the random SecretCipher data key `credential.key`, and the
 * host-agent `incoming/` folder. The rename moved all of those to `~/.lumina`,
 * so an upgraded install would otherwise start with an empty library — and a
 * freshly generated `credential.key` would make the old vault rows permanently
 * undecryptable.
 *
 * This is a pure filesystem move: at-rest blobs are sealed under a random
 * per-device key (see [com.lumina.domain.security.SecretCipher]), never under a
 * product-labeled KDF, so no key-derivation fallback is involved. Relocating
 * the key file together with the database restores both.
 *
 * The encryption cohort — [ENCRYPTION_COHORT_FILE_NAMES]: the key, the vault
 * database with its `-wal`/`-shm` sidecars, and the sealed config files — only
 * decrypts as a set, so it migrates as a set:
 *
 * - If the destination already holds its own initialized credentials (a
 *   differing `credential.key`, or a non-empty `lumina.db`) and they are not
 *   byte-identical to the legacy ones, NOTHING from the cohort moves: the
 *   legacy directory keeps its key, database and config intact, and a refusal
 *   note in the migration journal explains the manual recovery (copy the old
 *   key). Non-cohort files (recordings, `incoming/`, …) still migrate.
 * - Otherwise the whole cohort moves under a journal
 *   (`.lumina-migration-journal`) that records each completed move. If any
 *   member fails to move, the already-moved members are moved back so neither
 *   side is ever left with half a cohort; an interrupted run is detected on the
 *   next launch, which rolls the journaled files back before retrying.
 *
 * Remaining rules: never overwrite an existing file in the new directory,
 * never delete a legacy file that failed to move (it stays for a retry on the
 * next launch), and never delete a non-empty legacy directory.
 */
fun migrateLegacyLuminaFlexDirectory() {
    val home = System.getProperty("user.home").orEmpty().ifEmpty { "." }
    migrateLegacyConfigDirectory(
        legacyDir = Paths.get(home, ".luminaflex"),
        currentDir = Paths.get(home, ".lumina"),
    )
}

/**
 * Files that only make sense together: the random data key, the vault database
 * (with SQLite sidecars), and the config files whose secrets are sealed under
 * that key ([com.lumina.domain.security.SecretCipher], device-trust records).
 */
private val ENCRYPTION_COHORT_FILE_NAMES = listOf(
    "credential.key",
    "lumina.db",
    "lumina.db-wal",
    "lumina.db-shm",
    "config.json",
    "config.json.trusted-devices",
)

private const val DATABASE_FILE_NAME = "lumina.db"
private const val KEY_FILE_NAME = "credential.key"
private const val JOURNAL_FILE_NAME = ".lumina-migration-journal"
private const val JOURNAL_MOVE_PREFIX = "moved "

/**
 * Injected-roots core so tests can drive the migration against temp dirs.
 *
 * [cohortMover] moves a single cohort member; production uses [atomicMove]. It
 * exists because POSIX rename/unlink need only *directory* permissions, so no
 * per-file permission setup can deterministically fail exactly one cohort
 * member mid-run — tests inject a failing mover to prove the rollback instead.
 */
internal fun migrateLegacyConfigDirectory(
    legacyDir: Path,
    currentDir: Path,
    cohortMover: (source: Path, target: Path) -> Unit = ::atomicMove,
) {
    if (!Files.isDirectory(legacyDir)) return
    // Fast path: the current directory does not exist yet, so a single atomic
    // rename carries everything over (subdirectories included) with no
    // per-file window. Any failure falls through to the per-file migration.
    if (!Files.exists(currentDir)) {
        try {
            atomicMove(legacyDir, currentDir)
            println("INFO [LegacyConfigDirMigration] moved $legacyDir to $currentDir")
            return
        } catch (_: IOException) {
            // e.g. cross-device home; retry entry by entry below.
        }
    }
    try {
        Files.createDirectories(currentDir)
    } catch (error: IOException) {
        println(
            "WARN [LegacyConfigDirMigration] cannot create $currentDir; leaving " +
                "$legacyDir untouched. ${error::class.simpleName}: ${error.message}",
        )
        return
    }
    resumeInterruptedCohortMigration(legacyDir, currentDir, cohortMover)
    val cohort = ENCRYPTION_COHORT_FILE_NAMES.filter { Files.isRegularFile(legacyDir.resolve(it)) }
    val cohortRefused = cohort.isNotEmpty() && destinationHasConflictingCredentials(legacyDir, currentDir, cohort)
    when {
        cohortRefused -> recordCohortRefusal(currentDir.resolve(JOURNAL_FILE_NAME), legacyDir)
        cohort.isNotEmpty() -> migrateEncryptionCohort(legacyDir, currentDir, cohort, cohortMover)
    }
    val entries = listChildren(legacyDir) ?: return
    for (entry in entries) {
        // Cohort members were either moved above, rolled back to the legacy
        // directory, or must stay there by the refusal — never moved one by one.
        if (entry.fileName.toString() in ENCRYPTION_COHORT_FILE_NAMES) continue
        migrateEntry(entry, currentDir.resolve(entry.fileName))
    }
    // Best effort only: deleting a non-empty directory fails, which is exactly
    // the "never delete unmoved data" contract.
    runCatching { Files.delete(legacyDir) }
}

/**
 * Whether the destination is already initialized with credentials that cannot
 * decrypt (or cannot be proven to decrypt) the legacy cohort.
 *
 * A member already present at the destination only stays acceptable when it is
 * byte-identical to the legacy copy (the resumed state of an earlier cohort
 * move); an empty `lumina.db` is a contentless placeholder from a crashed
 * first run and never counts as state. A destination key without a legacy key
 * cannot be proven compatible either, so it also refuses.
 */
private fun destinationHasConflictingCredentials(legacyDir: Path, currentDir: Path, cohort: List<String>): Boolean {
    for (name in cohort) {
        val target = currentDir.resolve(name)
        if (!Files.isRegularFile(target)) continue
        if (name == DATABASE_FILE_NAME && fileSize(target) == 0L) continue
        if (!isSameBytes(legacyDir.resolve(name), target)) return true
    }
    return KEY_FILE_NAME !in cohort && Files.isRegularFile(currentDir.resolve(KEY_FILE_NAME))
}

/** Moves the whole cohort under a journal, rolling back on any failure. */
private fun migrateEncryptionCohort(
    legacyDir: Path,
    currentDir: Path,
    cohort: List<String>,
    cohortMover: (source: Path, target: Path) -> Unit,
) {
    val journalPath = currentDir.resolve(JOURNAL_FILE_NAME)
    val moved = mutableListOf<String>()
    if (!writeJournal(journalPath, moved)) {
        println(
            "WARN [LegacyConfigDirMigration] cannot write $journalPath; keeping the whole " +
                "legacy encryption cohort in place for a retried launch.",
        )
        return
    }
    for (name in cohort) {
        val source = legacyDir.resolve(name)
        val target = currentDir.resolve(name)
        if (Files.exists(target)) {
            // Byte-identical duplicate (proven by the conflict check) or the
            // empty database placeholder: nothing to carry over for this member.
            if (name == DATABASE_FILE_NAME && fileSize(target) == 0L) {
                runCatching { Files.deleteIfExists(target) }
            }
            if (Files.exists(target)) continue
        }
        try {
            cohortMover(source, target)
        } catch (error: IOException) {
            println(
                "WARN [LegacyConfigDirMigration] could not move $source to $target; rolling back the " +
                    "encryption cohort so neither side keeps half of it. ${error::class.simpleName}: ${error.message}",
            )
            rollBackMovedCohortMembers(moved, legacyDir, currentDir, journalPath, cohortMover)
            return
        }
        moved += name
        if (!appendJournalMove(journalPath, name)) {
            println(
                "WARN [LegacyConfigDirMigration] cannot journal the move of $name; rolling back the " +
                    "encryption cohort so neither side keeps half of it.",
            )
            rollBackMovedCohortMembers(moved, legacyDir, currentDir, journalPath, cohortMover)
            return
        }
    }
    println(
        "INFO [LegacyConfigDirMigration] moved the encryption cohort (${cohort.joinToString(", ")}) " +
            "from $legacyDir to $currentDir",
    )
    // The cohort is complete: the journal has served its purpose.
    runCatching { Files.deleteIfExists(journalPath) }
}

/** Moves already-migrated cohort members back so the cohort is whole at the origin again. */
private fun rollBackMovedCohortMembers(
    moved: List<String>,
    legacyDir: Path,
    currentDir: Path,
    journalPath: Path,
    cohortMover: (source: Path, target: Path) -> Unit,
) {
    for (name in moved.asReversed()) {
        try {
            cohortMover(currentDir.resolve(name), legacyDir.resolve(name))
        } catch (error: IOException) {
            println(
                "ERROR [LegacyConfigDirMigration] could not roll back $name to $legacyDir; it stays at " +
                    "${currentDir.resolve(name)} — recover it manually. ${error::class.simpleName}: ${error.message}",
            )
        }
    }
    // Keep only the members that are still away from the origin, so the next
    // launch resumes this rollback instead of assuming completion.
    val stillMoved = moved.filter { Files.exists(currentDir.resolve(it)) && !Files.exists(legacyDir.resolve(it)) }
    if (stillMoved.isEmpty()) {
        runCatching { Files.deleteIfExists(journalPath) }
    } else {
        writeJournal(journalPath, stillMoved)
    }
}

/**
 * An interrupted cohort migration leaves a journal listing the files it already
 * moved. Roll them back deterministically (the same run then retries the whole
 * cohort against the restored origin), so an interrupted launch can never leave
 * the key on one side and the database on the other.
 */
private fun resumeInterruptedCohortMigration(legacyDir: Path, currentDir: Path, cohortMover: (source: Path, target: Path) -> Unit) {
    val journalPath = currentDir.resolve(JOURNAL_FILE_NAME)
    val moved = try {
        Files.readAllLines(journalPath)
            .map { it.trim() }
            .filter { it.startsWith(JOURNAL_MOVE_PREFIX) }
            .map { it.removePrefix(JOURNAL_MOVE_PREFIX) }
            .filter { it in ENCRYPTION_COHORT_FILE_NAMES }
    } catch (_: IOException) {
        return // no journal: nothing to resume
    }
    if (moved.isEmpty()) {
        // A refusal marker or an empty leftover journal; the conflict check
        // below re-derives the refusal, so the marker need not survive.
        runCatching { Files.deleteIfExists(journalPath) }
        return
    }
    println(
        "INFO [LegacyConfigDirMigration] found an incomplete migration journal; rolling back " +
            "${moved.size} cohort file(s) before retrying",
    )
    rollBackMovedCohortMembers(moved, legacyDir, currentDir, journalPath, cohortMover)
}

/** Notes in the journal why the legacy directory was deliberately kept intact. */
private fun recordCohortRefusal(journalPath: Path, legacyDir: Path) {
    runCatching {
        Files.write(
            journalPath,
            "refused destination already has its own credentials; legacy cohort kept at $legacyDir\n"
                .toByteArray(),
        )
    }
    println(
        "WARN [LegacyConfigDirMigration] legacy .luminaflex kept: this installation already has its " +
            "own credentials; recover manually by copying the old key",
    )
}

/** (Re)writes the journal from scratch; false (after logging) when it cannot be written. */
private fun writeJournal(journalPath: Path, moved: List<String>): Boolean = try {
    Files.write(journalPath, moved.map { "$JOURNAL_MOVE_PREFIX$it\n" }.joinToString("").toByteArray())
    true
} catch (error: IOException) {
    println(
        "WARN [LegacyConfigDirMigration] cannot write migration journal $journalPath. " +
            "${error::class.simpleName}: ${error.message}",
    )
    false
}

private fun appendJournalMove(journalPath: Path, name: String): Boolean = try {
    Files.write(
        journalPath,
        "$JOURNAL_MOVE_PREFIX$name\n".toByteArray(),
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND,
    )
    true
} catch (error: IOException) {
    println(
        "WARN [LegacyConfigDirMigration] cannot append to migration journal $journalPath. " +
            "${error::class.simpleName}: ${error.message}",
    )
    false
}

private fun fileSize(path: Path): Long = try {
    Files.size(path)
} catch (_: IOException) {
    -1L
}

private fun isSameBytes(left: Path, right: Path): Boolean {
    val leftBytes = readBytesOrNull(left) ?: return false
    val rightBytes = readBytesOrNull(right) ?: return false
    return leftBytes.contentEquals(rightBytes)
}

private fun readBytesOrNull(path: Path): ByteArray? = try {
    Files.readAllBytes(path)
} catch (_: IOException) {
    null
}

private fun migrateEntry(source: Path, target: Path) {
    if (Files.exists(target)) {
        println(
            "WARN [LegacyConfigDirMigration] not overwriting existing $target; " +
                "keeping the legacy copy at $source",
        )
        return
    }
    if (Files.isDirectory(source)) {
        try {
            Files.createDirectories(target)
        } catch (error: IOException) {
            println(
                "WARN [LegacyConfigDirMigration] cannot create $target; leaving $source " +
                    "in place. ${error::class.simpleName}: ${error.message}",
            )
            return
        }
        val children = listChildren(source) ?: return
        for (child in children) {
            migrateEntry(child, target.resolve(child.fileName))
        }
        runCatching { Files.delete(source) }
        return
    }
    try {
        atomicMove(source, target)
    } catch (error: IOException) {
        println(
            "WARN [LegacyConfigDirMigration] could not move $source to $target; leaving " +
                "the legacy copy in place. ${error::class.simpleName}: ${error.message}",
        )
    }
}

/** Sorted children of [dir], or `null` (after logging) when listing fails. */
private fun listChildren(dir: Path): List<Path>? = try {
    Files.newDirectoryStream(dir).use { entries -> entries.asSequence().sorted().toList() }
} catch (error: IOException) {
    println(
        "WARN [LegacyConfigDirMigration] cannot list $dir; leaving it in place. " +
            "${error::class.simpleName}: ${error.message}",
    )
    null
}

private fun atomicMove(source: Path, target: Path) {
    try {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        // Filesystems without atomic rename (e.g. FAT) still get a plain move.
        Files.move(source, target)
    }
}
