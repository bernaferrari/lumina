@file:JvmName("LegacyConfigDirMigrationKillHookMain")

package com.lumina.domain.platform

import java.nio.file.Path

/**
 * Test-only child-process harness for the subprocess-kill regression tests
 * ([LegacyConfigDirMigrationKillTest]). It runs the REAL migration core with
 * an injected counting mover built on the production [atomicMove], and can
 * park the process at an exact crash point:
 *
 * - `block-after` N: after the Nth completed move — strictly between the
 *   rename and its journal append, the exact window a hard kill (power loss,
 *   SIGKILL) could hit. Only the parent's kill ends the process; no further
 *   migration code runs, so the journal never records move N.
 * - `fail-on` NAME: that member's move fails with an IOException before it
 *   happens, driving the in-process rollback path (whose return-moves count
 *   toward `block-after` too, so a kill can land mid-rollback).
 *
 * Output protocol (stdout, flushed): `MOVED <n> <name>` per executed move,
 * `BLOCK <n>` when parked, `DONE` when the migration returned normally.
 *
 * Usage: `java -cp <test-classpath> com.lumina.domain.platform.LegacyConfigDirMigrationKillHookMain \
 * <legacyDir> <currentDir> <block-after> <fail-on|->`
 */
fun main(args: Array<String>) {
    val legacyDir = Path.of(args[0])
    val currentDir = Path.of(args[1])
    val blockAfterMove = args[2].toInt()
    val failOn = args.getOrNull(3)?.takeUnless { it == "-" }
    var moves = 0
    val mover: (Path, Path) -> Unit = { source, target ->
        if (source.fileName.toString() == failOn) {
            throw java.io.IOException("simulated failure moving $failOn")
        }
        atomicMove(source, target)
        moves++
        println("MOVED $moves ${source.fileName}")
        System.out.flush()
        if (moves == blockAfterMove) {
            println("BLOCK $moves")
            System.out.flush()
            // Park exactly in the crash window: the rename is durable but the
            // journal append for THIS move has not run. Never returns; the
            // parent's destroyForcibly() ends the process from outside.
            while (true) Thread.sleep(1_000)
        }
    }
    migrateLegacyConfigDirectory(legacyDir, currentDir, cohortMover = mover)
    println("DONE")
    System.out.flush()
}
