package com.lumina.domain.platform

import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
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
 *   note in the migration journal explains the manual recovery (the legacy set
 *   is preserved intact and must be recovered as a unit or the device
 *   re-paired — never by copying individual files such as the key into this
 *   installation). Non-cohort files (recordings, `incoming/`, …) still migrate.
 * - Otherwise the whole cohort moves under a write-ahead journal
 *   (`.lumina-migration-journal`): the PLAN — the full intended cohort list
 *   plus a state marker — is durably recorded BEFORE the first move, and each
 *   completed move is appended (and forced) after it happens. If any member
 *   fails to move, the already-moved members are moved back so neither side is
 *   ever left with half a cohort.
 * - RECOVERY runs at the start of every launch, before the conflict checks: a
 *   leftover journal is reconciled against BOTH locations for every planned
 *   member. A member sitting at the destination without a journal line is a
 *   completed-but-unrecorded move (the rename survived a crash that the
 *   journal append did not); it is journaled and the migration continues
 *   deterministically to completion. An ambiguous or rollback-marked journal
 *   rolls every moved member back to the origin instead. Only once recovery
 *   reaches a coherent state (no journal) does the normal conflict-check and
 *   migrate logic run — a restart can therefore never mistake a half-moved
 *   cohort for a destination conflict.
 *
 * Durability: every journal write goes through [FileChannel.force] so the plan
 *   survives a power loss, and the parent directory entry is forced best
 *   effort (see [forceDirectoryEntry]). Remaining rules: never overwrite an
 *   existing file in the new directory, never delete a legacy file that failed
 *   to move (it stays for a retry on the next launch), and never delete a
 *   non-empty legacy directory.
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
private const val JOURNAL_PLAN_PREFIX = "plan "
private const val JOURNAL_STATE_PREFIX = "state "
private const val JOURNAL_STATE_MOVING = "moving"
private const val JOURNAL_STATE_ROLLING_BACK = "rolling-back"

/** The journal's full parsed content; [plan]/[state] are `null` for legacy or marker-only journals. */
private data class MigrationJournal(val plan: List<String>?, val state: String?, val moved: List<String>)

/** Where recovery finds one planned cohort member. */
private enum class CohortMemberPlacement {
    /** Only at the destination: a completed move (journaled or not). */
    AT_DESTINATION,

    /** Only at the origin: not moved yet (or already rolled back). */
    AT_ORIGIN,

    /** Both sides, byte-identical: an earlier duplicate the forward path tolerates. */
    DUPLICATE,

    /** Both sides with different bytes, or neither: external interference — refuse to guess. */
    AMBIGUOUS,
}

/**
 * Injected-roots core so tests can drive the migration against temp dirs.
 *
 * [cohortMover] moves a single cohort member; production uses [atomicMove]. It
 * exists because POSIX rename/unlink need only *directory* permissions, so no
 * per-file permission setup can deterministically fail exactly one cohort
 * member mid-run — tests inject a failing (or kill-parking) mover to prove the
 * rollback and crash-recovery paths instead.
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
    recoverInterruptedCohortMigration(legacyDir, currentDir, cohortMover)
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

/**
 * Moves the whole cohort under a write-ahead journal, rolling back on any
 * failure.
 *
 * The plan (full cohort list + `moving` state marker) is forced to disk BEFORE
 * the first rename so a crash at any later point leaves enough information to
 * reconcile: without it, a restart would recompute the cohort from whatever is
 * still at the origin and mistake the already-moved members for a destination
 * conflict.
 */
private fun migrateEncryptionCohort(
    legacyDir: Path,
    currentDir: Path,
    cohort: List<String>,
    cohortMover: (source: Path, target: Path) -> Unit,
) {
    val journalPath = currentDir.resolve(JOURNAL_FILE_NAME)
    if (!writeJournalForced(journalPath, cohort, JOURNAL_STATE_MOVING, emptyList())) {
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
            // Include the current member: a failed move is harmlessly skipped
            // (rollback filters to members actually away from the origin), but
            // a move that succeeded past a late I/O error must not stay split.
            rollBackMovedCohortMembers(cohort.takeWhile { it != name } + name, legacyDir, currentDir, journalPath, cohortMover)
            return
        }
        if (!appendJournalMoveForced(journalPath, name)) {
            println(
                "WARN [LegacyConfigDirMigration] cannot journal the move of $name; rolling back the " +
                    "encryption cohort so neither side keeps half of it.",
            )
            // The move SUCCEEDED but its journal record did not: the current
            // member is away from the origin and must roll back with the rest,
            // or this run leaves the key/database split until a restart.
            rollBackMovedCohortMembers(cohort.takeWhile { it != name } + name, legacyDir, currentDir, journalPath, cohortMover)
            return
        }
    }
    println(
        "INFO [LegacyConfigDirMigration] moved the encryption cohort (${cohort.joinToString(", ")}) " +
            "from $legacyDir to $currentDir",
    )
    // The cohort is complete: the journal has served its purpose.
    deleteJournal(journalPath)
}

/**
 * Reconcile a leftover journal from an interrupted run, BEFORE any conflict
 * check: the filesystem is the source of truth for where each PLANNED member
 * actually is, and the plan remembers members that already left the origin
 * (the recomputed cohort cannot).
 *
 * - A member at the destination without a journal line is a
 *   completed-but-unrecorded move — journal it and continue the migration
 *   forward to deterministic completion (a coherent `moving` journal only).
 * - A `rolling-back` journal, or any member the plan cannot account for
 *   (different bytes on both sides, or missing everywhere), is ambiguous:
 *   roll every moved member back to the origin so the cohort is whole there
 *   again, and let the normal flow retry from scratch.
 * - A journal without a plan (refusal marker, or the pre-plan legacy format)
 *   cannot know the intended cohort: markers are simply dropped (the conflict
 *   check below re-derives refusals) and legacy moved-lists roll back.
 */
private fun recoverInterruptedCohortMigration(legacyDir: Path, currentDir: Path, cohortMover: (source: Path, target: Path) -> Unit) {
    val journalPath = currentDir.resolve(JOURNAL_FILE_NAME)
    val journal = readMigrationJournal(journalPath) ?: return // no journal: nothing to recover
    if (journal.plan == null) {
        if (journal.moved.isEmpty()) {
            // A refusal marker or an empty leftover journal; the conflict check
            // re-derives the refusal, so the marker need not survive.
            runCatching { Files.deleteIfExists(journalPath) }
            return
        }
        val away = journal.moved.filter { isAwayFromOrigin(it, legacyDir, currentDir) }
        if (away.isEmpty()) {
            runCatching { Files.deleteIfExists(journalPath) }
            return
        }
        println(
            "INFO [LegacyConfigDirMigration] found a planless migration journal; rolling back " +
                "${away.size} cohort file(s) before retrying",
        )
        rollBackMovedCohortMembers(away, legacyDir, currentDir, journalPath, cohortMover)
        return
    }
    val plan = journal.plan
    val placements = plan.associateWith { placementOf(it, legacyDir, currentDir) }
    val ambiguous = placements.filterValues { it == CohortMemberPlacement.AMBIGUOUS }.keys
    val movedMembers = placements.filterValues {
        it == CohortMemberPlacement.AT_DESTINATION || it == CohortMemberPlacement.DUPLICATE
    }.keys.toList()
    if (journal.state == JOURNAL_STATE_ROLLING_BACK || ambiguous.isNotEmpty()) {
        if (ambiguous.isNotEmpty()) {
            println(
                "WARN [LegacyConfigDirMigration] migration journal is ambiguous for " +
                    "${ambiguous.joinToString(", ")}; rolling the cohort back to $legacyDir",
            )
        } else {
            println(
                "INFO [LegacyConfigDirMigration] resuming an interrupted rollback of the encryption cohort",
            )
        }
        rollBackPlannedMembers(movedMembers, legacyDir, currentDir, journalPath, cohortMover)
        return
    }
    // A coherent forward journal: record the completed-but-unrecorded moves,
    // then finish the plan deterministically.
    println(
        "INFO [LegacyConfigDirMigration] found an interrupted migration journal; " +
            "completing the planned cohort move deterministically",
    )
    for (name in plan) {
        when (placements.getValue(name)) {
            CohortMemberPlacement.AT_DESTINATION, CohortMemberPlacement.DUPLICATE ->
                // Record a completed-but-unrecorded move (the rename survived
                // a crash the journal append did not); a settled duplicate
                // counts as moved the same way the forward path treats it.
                if (name !in journal.moved) appendJournalMoveForced(journalPath, name)
            CohortMemberPlacement.AT_ORIGIN -> {
                try {
                    cohortMover(legacyDir.resolve(name), currentDir.resolve(name))
                } catch (error: IOException) {
                    println(
                        "WARN [LegacyConfigDirMigration] could not complete the recovery move of $name; " +
                            "rolling the cohort back to $legacyDir. ${error::class.simpleName}: ${error.message}",
                    )
                    rollBackPlannedMembers(
                        (movedMembers + plan.takeWhile { it != name }).distinct(),
                        legacyDir,
                        currentDir,
                        journalPath,
                        cohortMover,
                    )
                    return
                }
                appendJournalMoveForced(journalPath, name)
            }
            CohortMemberPlacement.AMBIGUOUS -> return // handled above; unreachable
        }
    }
    println("INFO [LegacyConfigDirMigration] recovery completed the planned cohort move")
    deleteJournal(journalPath)
}

/** Where one planned member actually is; the journal never overrides this. */
private fun placementOf(name: String, legacyDir: Path, currentDir: Path): CohortMemberPlacement {
    val atOrigin = Files.isRegularFile(legacyDir.resolve(name))
    val atDestination = Files.isRegularFile(currentDir.resolve(name))
    return when {
        atDestination && !atOrigin -> CohortMemberPlacement.AT_DESTINATION
        atOrigin && !atDestination -> CohortMemberPlacement.AT_ORIGIN
        atOrigin && atDestination ->
            if (isSameBytes(legacyDir.resolve(name), currentDir.resolve(name))) {
                CohortMemberPlacement.DUPLICATE
            } else {
                CohortMemberPlacement.AMBIGUOUS
            }
        else -> CohortMemberPlacement.AMBIGUOUS
    }
}

private fun isAwayFromOrigin(name: String, legacyDir: Path, currentDir: Path): Boolean =
    Files.exists(currentDir.resolve(name)) && !Files.exists(legacyDir.resolve(name))

/** Moves already-migrated cohort members back so the cohort is whole at the origin again. */
private fun rollBackMovedCohortMembers(
    moved: List<String>,
    legacyDir: Path,
    currentDir: Path,
    journalPath: Path,
    cohortMover: (source: Path, target: Path) -> Unit,
) {
    rollBackPlannedMembers(moved, legacyDir, currentDir, journalPath, cohortMover)
}

/**
 * Roll members back to the origin under the journal's `rolling-back` marker,
 * so an interrupted rollback resumes as a rollback instead of flip-flopping
 * back to a forward completion.
 */
private fun rollBackPlannedMembers(
    moved: List<String>,
    legacyDir: Path,
    currentDir: Path,
    journalPath: Path,
    cohortMover: (source: Path, target: Path) -> Unit,
) {
    // Only members that are actually AWAY from the origin move back. A member
    // present on both sides (a byte-identical duplicate the forward path
    // tolerates) already leaves the cohort whole at the origin, and deleting
    // the destination copy would destroy a pre-existing file this run never
    // created; a differing-bytes pair is ambiguous data this mover must not
    // overwrite on either side.
    val away = moved.filter { isAwayFromOrigin(it, legacyDir, currentDir) }
    writeJournalForced(journalPath, away, JOURNAL_STATE_ROLLING_BACK, away)
    for (name in away.asReversed()) {
        val target = currentDir.resolve(name)
        val origin = legacyDir.resolve(name)
        try {
            cohortMover(target, origin)
        } catch (error: IOException) {
            println(
                "ERROR [LegacyConfigDirMigration] could not roll back $name to $legacyDir; it stays at " +
                    "$target — recover it manually. ${error::class.simpleName}: ${error.message}",
            )
        }
    }
    // Keep only the members that are still away from the origin, so the next
    // launch resumes this rollback instead of assuming completion.
    val stillMoved = away.filter { isAwayFromOrigin(it, legacyDir, currentDir) }
    if (stillMoved.isEmpty()) {
        deleteJournal(journalPath)
    } else {
        writeJournalForced(journalPath, stillMoved, JOURNAL_STATE_ROLLING_BACK, stillMoved)
    }
}

/**
 * Notes in the journal why the legacy directory was deliberately kept intact.
 * Never suggest copying part of the cohort (e.g. the key) into an already
 * initialized installation: the set only decrypts as a unit.
 */
private fun recordCohortRefusal(journalPath: Path, legacyDir: Path) {
    runCatching {
        Files.write(
            journalPath,
            (
                "refused destination already has its own credentials; the legacy set is preserved intact at " +
                    "$legacyDir and must be recovered as a unit (every cohort file together) or the device " +
                    "re-paired. Never copy individual files such as the key into this installation.\n"
                ).toByteArray(),
        )
    }
    println(
        "WARN [LegacyConfigDirMigration] legacy .luminaflex kept: this installation already has its " +
            "own credentials; the legacy set is preserved intact and must be recovered as a unit or the " +
            "device re-paired — copying individual files into this installation is never safe",
    )
}

/** Parse the journal; `null` when it cannot be read (absent counts as nothing to recover). */
private fun readMigrationJournal(journalPath: Path): MigrationJournal? = try {
    var plan: List<String>? = null
    var state: String? = null
    val moved = mutableListOf<String>()
    for (rawLine in Files.readAllLines(journalPath)) {
        val line = rawLine.trim()
        when {
            line.startsWith(JOURNAL_PLAN_PREFIX) ->
                plan = line.removePrefix(JOURNAL_PLAN_PREFIX)
                    .split(',')
                    .map(String::trim)
                    .filter { it.isNotEmpty() }
            line.startsWith(JOURNAL_STATE_PREFIX) -> state = line.removePrefix(JOURNAL_STATE_PREFIX)
            line.startsWith(JOURNAL_MOVE_PREFIX) -> moved += line.removePrefix(JOURNAL_MOVE_PREFIX)
            else -> Unit // refusal markers and future lines never block recovery
        }
    }
    MigrationJournal(
        plan = plan?.filter { it in ENCRYPTION_COHORT_FILE_NAMES }?.takeIf { it.isNotEmpty() },
        state = state,
        moved = moved.filter { it in ENCRYPTION_COHORT_FILE_NAMES },
    )
} catch (_: IOException) {
    null
}

/**
 * (Re)writes the journal from scratch — plan, state marker, and moved list —
 * and forces it to disk ([FileChannel.force] plus a best-effort parent
 * directory entry force); false (after logging) when it cannot be written.
 */
private fun writeJournalForced(journalPath: Path, plan: List<String>, state: String, moved: List<String>): Boolean {
    val lines = buildList {
        if (plan.isNotEmpty()) add("$JOURNAL_PLAN_PREFIX${plan.joinToString(",")}")
        add("$JOURNAL_STATE_PREFIX$state")
        moved.forEach { add("$JOURNAL_MOVE_PREFIX$it") }
    }
    return try {
        RandomAccessFile(journalPath.toFile(), "rw").use { file ->
            file.setLength(0)
            file.write(lines.joinToString("\n", postfix = "\n").toByteArray())
            file.channel.force(true)
        }
        true
    } catch (error: IOException) {
        println(
            "WARN [LegacyConfigDirMigration] cannot write migration journal $journalPath. " +
                "${error::class.simpleName}: ${error.message}",
        )
        false
    }.also { if (it) forceDirectoryEntry(journalPath.parent) }
}

/** Appends one completed move and forces it to disk before the caller proceeds. */
private fun appendJournalMoveForced(journalPath: Path, name: String): Boolean = try {
    FileChannel.open(
        journalPath,
        StandardOpenOption.CREATE,
        StandardOpenOption.WRITE,
        StandardOpenOption.APPEND,
    ).use { channel ->
        channel.write(ByteBuffer.wrap("$JOURNAL_MOVE_PREFIX$name\n".toByteArray()))
        channel.force(true)
    }
    true
} catch (error: IOException) {
    println(
        "WARN [LegacyConfigDirMigration] cannot append to migration journal $journalPath. " +
            "${error::class.simpleName}: ${error.message}",
    )
    false
}

/** Removes a journal whose purpose is complete, keeping the directory entry durable too. */
private fun deleteJournal(journalPath: Path) {
    runCatching { Files.deleteIfExists(journalPath) }
    forceDirectoryEntry(journalPath.parent)
}

/**
 * Best-effort durability for a file's directory entry. POSIX requires fsync on
 * the parent directory for a rename/creation to survive power loss; the JDK
 * NIO file channels cannot open directories on every platform (Windows refuses
 * outright, and providers may reject read-only directory channels), so this is
 * genuinely best effort: where the open fails, only the file contents were
 * forced and a crash could still lose the journal's directory entry itself.
 * That residual window is accepted because the recovery path also tolerates a
 * lost journal (a planless restart simply retries the move per file).
 */
private fun forceDirectoryEntry(directory: Path?) {
    if (directory == null) return
    runCatching {
        FileChannel.open(directory, StandardOpenOption.READ).use { it.force(true) }
    }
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

internal fun atomicMove(source: Path, target: Path) {
    try {
        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
        // Filesystems without atomic rename (e.g. FAT) still get a plain move.
        Files.move(source, target)
    }
}
