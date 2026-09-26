package com.lumina.domain.platform

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption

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
 * Rules: never overwrite an existing file in the new directory, never delete a
 * legacy file that failed to move (it stays for a retry on the next launch),
 * and never delete a non-empty legacy directory.
 */
fun migrateLegacyLuminaFlexDirectory() {
    val home = System.getProperty("user.home").orEmpty().ifEmpty { "." }
    migrateLegacyConfigDirectory(
        legacyDir = Paths.get(home, ".luminaflex"),
        currentDir = Paths.get(home, ".lumina"),
    )
}

/** Injected-roots core so tests can drive the migration against temp dirs. */
internal fun migrateLegacyConfigDirectory(legacyDir: Path, currentDir: Path) {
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
    val entries = listChildren(legacyDir) ?: return
    for (entry in entries) {
        migrateEntry(entry, currentDir.resolve(entry.fileName))
    }
    // Best effort only: deleting a non-empty directory fails, which is exactly
    // the "never delete unmoved data" contract.
    runCatching { Files.delete(legacyDir) }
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
