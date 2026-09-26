package com.lumina.domain.platform

import org.junit.Assume.assumeTrue
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Subprocess-kill regression tests for the write-ahead cohort migration: a
 * REAL child JVM runs the real migration with a kill-parking mover (see
 * [LegacyConfigDirMigrationKillHook] for the mechanism), the parent
 * `destroyForcibly()`s it inside the crash window after a completed rename but
 * before its journal append, and a fresh child invocation must then recover a
 * COHERENT cohort — fully migrated together or fully rolled back together,
 * never key-in-new/db-in-old (the reviewer-reproduced flaw: such a restart
 * used to mistake the half-moved cohort for a destination conflict).
 */
class LegacyConfigDirMigrationKillTest {
    private val journalName = ".lumina-migration-journal"
    private val cohortNames = listOf(
        "credential.key",
        "lumina.db",
        "lumina.db-wal",
        "lumina.db-shm",
        "config.json",
        "config.json.trusted-devices",
    )

    private class Roots(val root: Path) {
        val legacy: Path = root.resolve(".luminaflex")
        val current: Path = root.resolve(".lumina")

        fun cleanup() {
            Files.walk(root).sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } }
        }
    }

    private fun rootsWithFullCohort(): Roots {
        val root = Files.createTempDirectory("lumina-migration-kill")
        val roots = Roots(root)
        Files.createDirectories(roots.legacy)
        Files.createDirectories(roots.current)
        cohortNames.forEachIndexed { index, name -> Files.write(roots.legacy.resolve(name), ByteArray(8 + index * 8) { it.toByte() }) }
        return roots
    }

    private fun childCommand(): List<String>? {
        val classpath = System.getProperty("java.class.path").orEmpty().ifBlank { return null }
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        return listOf(java, "-cp", classpath, "com.lumina.domain.platform.LegacyConfigDirMigrationKillHookMain")
    }

    /** Runs one child migration; kills it at its `BLOCK` line when [killAtBlock]. */
    private fun runChild(roots: Roots, blockAfterMove: Int, failOn: String? = null, killAtBlock: Boolean, timeoutSeconds: Long = 90) {
        val command = childCommand() ?: fail("test JVM exposes no java.class.path for the child process")
        val process = ProcessBuilder(
            command + listOf(roots.legacy.toString(), roots.current.toString(), blockAfterMove.toString(), failOn ?: "-"),
        )
            .redirectErrorStream(true)
            .start()
        val output = StringBuilder()
        var parked = false
        var finished = false
        val reader = Thread {
            BufferedReader(InputStreamReader(process.inputStream)).use { lines ->
                while (true) {
                    val line = lines.readLine() ?: break
                    synchronized(output) { output.appendLine(line) }
                    if (line.startsWith("BLOCK ")) parked = true
                    if (line == "DONE") finished = true
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        try {
            if (killAtBlock) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
                while (!parked && process.isAlive && System.nanoTime() < deadline) Thread.sleep(20)
                assertTrue(parked, "child never parked at its kill point; output:\n$output")
                process.destroyForcibly()
                assertTrue(process.waitFor(timeoutSeconds, TimeUnit.SECONDS), "child did not die after kill")
                assertTrue(process.exitValue() != 0, "child must die by kill, not exit normally")
            } else {
                assertTrue(process.waitFor(timeoutSeconds, TimeUnit.SECONDS), "child did not finish; output:\n$output")
                assertTrue(finished, "child finished without DONE; output:\n$output")
                assertEquals(0, process.exitValue(), "child migration failed; output:\n$output")
            }
        } finally {
            process.destroyForcibly()
            reader.join(TimeUnit.SECONDS.toMillis(5))
        }
    }

    /** The coherence invariant: the cohort lives on exactly one side, never split. */
    private fun assertCoherentCohort(roots: Roots, where: String) {
        val dir = when (where) {
            "current" -> roots.current
            "legacy" -> roots.legacy
            else -> fail("unknown side $where")
        }
        for (name in cohortNames) {
            assertTrue(Files.isRegularFile(dir.resolve(name)), "$name must be present in $dir")
        }
        val other = if (where == "current") roots.legacy else roots.current
        // Byte-identical duplicates on the other side are tolerated by design;
        // a MISSING member or a differing split is the coherence violation.
        for (name in cohortNames) {
            val otherCopy = other.resolve(name)
            if (Files.exists(otherCopy)) {
                assertTrue(
                    Files.readAllBytes(dir.resolve(name)).contentEquals(Files.readAllBytes(otherCopy)),
                    "$name exists on both sides with DIFFERENT bytes - the cohort is split",
                )
            }
        }
        if (where == "current") {
            assertFalse(Files.exists(roots.current.resolve(journalName)), "a completed migration leaves no journal")
        }
    }

    @Test
    fun killAfterEveryMovePositionRecoversAFullyMigratedCohort() {
        assumeTrue("child-process kills need a resolvable java classpath", childCommand() != null)
        for (position in 1..cohortNames.size) {
            val roots = rootsWithFullCohort()
            try {
                // Kill strictly between move #position and its journal append.
                runChild(roots, blockAfterMove = position, killAtBlock = true)

                // Restart in a NEW process invocation: recovery must reconcile
                // the unrecorded move and complete the cohort deterministically
                // - never mistake it for a destination conflict.
                runChild(roots, blockAfterMove = 0, killAtBlock = false)
                assertCoherentCohort(roots, "current")

                // And the migrated state is stable across further launches.
                runChild(roots, blockAfterMove = 0, killAtBlock = false)
                assertCoherentCohort(roots, "current")
            } finally {
                roots.cleanup()
            }
        }
    }

    @Test
    fun killDuringRollbackRecoversACoherentCohort() {
        assumeTrue("child-process kills need a resolvable java classpath", childCommand() != null)
        val roots = rootsWithFullCohort()
        try {
            // config.json's move fails after four members moved, so the
            // rollback starts; the kill lands after the rollback's SECOND
            // return-move - mid-rollback, with members on both sides.
            runChild(roots, blockAfterMove = 6, failOn = "config.json", killAtBlock = true)

            runChild(roots, blockAfterMove = 0, killAtBlock = false)
            assertCoherentCohort(roots, "current")
            for (name in cohortNames) {
                assertFalse(Files.exists(roots.legacy.resolve(name)), "$name left the legacy dir after recovery")
            }
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun killDuringRollbackWithoutRecoveryNeverSplitsTheCohort() {
        assumeTrue("child-process kills need a resolvable java classpath", childCommand() != null)
        val roots = rootsWithFullCohort()
        try {
            // Same mid-rollback kill, but assert the crash state itself: every
            // member that LEFT the origin is back or the journal says
            // rolling-back, and the key never sits alone at the destination
            // with the database still at the origin unjournaled.
            runChild(roots, blockAfterMove = 6, failOn = "config.json", killAtBlock = true)

            val journal = Files.readString(roots.current.resolve(journalName))
            assertTrue(journal.contains("state rolling-back"), "an interrupted rollback journals its state; got: <$journal>")
            // The rollback reverses order: config.json (unmoved), then shm and
            // wal have returned; lumina.db is the parked (6th) move returning;
            // credential.key is still away - and journaled as moved.
            assertTrue(Files.exists(roots.legacy.resolve("lumina.db-wal")), "wal returned to the origin")
            assertFalse(Files.exists(roots.current.resolve("lumina.db-wal")), "wal left the destination")
            assertTrue(journal.contains("moved credential.key"), "the still-away key stays journaled: <$journal>")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun crashWindowStateIsNeverMistakenForADestinationConflict() {
        assumeTrue("child-process kills need a resolvable java classpath", childCommand() != null)
        val roots = rootsWithFullCohort()
        try {
            // The exact reviewer-reproduced shape: credential.key is at the
            // destination, its journal append never ran, and the database is
            // still at the origin. A restart must NOT refuse.
            runChild(roots, blockAfterMove = 1, killAtBlock = true)
            assertTrue(Files.exists(roots.current.resolve("credential.key")), "the killed move completed")
            assertTrue(Files.exists(roots.current.resolve(journalName)), "the write-ahead journal survived the kill")

            runChild(roots, blockAfterMove = 0, killAtBlock = false)

            val journal = roots.current.resolve(journalName)
            assertFalse(Files.exists(journal), "no refusal journal - the restart completed the migration")
            for (name in cohortNames) {
                assertTrue(Files.isRegularFile(roots.current.resolve(name)), "$name must be at the destination")
                assertFalse(Files.exists(roots.legacy.resolve(name)), "$name must have left the origin")
            }
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun inProcessRestartAlsoRecoversTheUnrecordedMove() {
        // The same crash shape recovered by calling the migration directly in
        // this process: recovery runs at the start of EVERY invocation.
        val roots = rootsWithFullCohort()
        try {
            runChild(roots, blockAfterMove = 1, killAtBlock = true)

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertCoherentCohort(roots, "current")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun journalPlanSurvivesWithoutAMoveRecorded() {
        // Killed between the forced PLAN write and the first rename is not
        // directly reachable through the mover hook (the park point is after a
        // move), so pre-seed that state directly: the plan is durable, nothing
        // moved, nothing journaled as moved.
        val roots = rootsWithFullCohort()
        try {
            Files.write(
                roots.current.resolve(journalName),
                "plan ${cohortNames.joinToString(",")}\nstate moving\n".toByteArray(),
            )

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertCoherentCohort(roots, "current")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun ambiguousJournalRollsBackAndRefusesOnARealConflict() {
        val roots = rootsWithFullCohort()
        try {
            // External interference put a DIFFERENT wal on both sides: the
            // plan cannot account for it, so recovery rolls the journaled
            // members home; the differing destination wal then re-derives the
            // honest refusal.
            Files.move(roots.legacy.resolve("credential.key"), roots.current.resolve("credential.key"))
            Files.move(roots.legacy.resolve("lumina.db"), roots.current.resolve("lumina.db"))
            Files.write(roots.current.resolve("lumina.db-wal"), ByteArray(64) { (it * 7).toByte() })
            Files.write(
                roots.current.resolve(journalName),
                "plan ${cohortNames.joinToString(",")}\nstate moving\nmoved credential.key\nmoved lumina.db\n".toByteArray(),
            )

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            val journal = Files.readString(roots.current.resolve(journalName))
            assertTrue(journal.contains("refused"), "the differing destination state re-derives the refusal: <$journal>")
            assertTrue(journal.contains("as a unit"), "the guidance demands unit recovery: <$journal>")
            assertFalse(journal.contains("copying the old key"), "the guidance never suggests copying the key in: <$journal>")
            for (name in cohortNames) {
                assertTrue(Files.isRegularFile(roots.legacy.resolve(name)), "$name rolled back to the origin")
            }
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun rollingBackJournalResumesItsRollbackThenRemigrates() {
        val roots = rootsWithFullCohort()
        try {
            // A rollback was interrupted after the database returned but with
            // the key still away: the journal says rolling-back, so recovery
            // finishes the rollback instead of completing forward, and the
            // normal flow then migrates the restored cohort in one piece.
            Files.move(roots.legacy.resolve("credential.key"), roots.current.resolve("credential.key"))
            Files.move(roots.legacy.resolve("lumina.db"), roots.current.resolve("lumina.db"))
            Files.move(roots.current.resolve("lumina.db"), roots.legacy.resolve("lumina.db"))
            Files.write(
                roots.current.resolve(journalName),
                "plan ${cohortNames.joinToString(",")}\nstate rolling-back\nmoved credential.key\nmoved lumina.db\n".toByteArray(),
            )

            migrateLegacyConfigDirectory(roots.legacy, roots.current)

            assertCoherentCohort(roots, "current")
        } finally {
            roots.cleanup()
        }
    }

    @Test
    fun childHarnessReportsItsMoves() {
        assumeTrue("child-process kills need a resolvable java classpath", childCommand() != null)
        val roots = rootsWithFullCohort()
        try {
            runChild(roots, blockAfterMove = 0, killAtBlock = false)
            assertCoherentCohort(roots, "current")
        } finally {
            roots.cleanup()
        }
    }
}
