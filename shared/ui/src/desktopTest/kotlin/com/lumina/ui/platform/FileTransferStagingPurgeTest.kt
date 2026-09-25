package com.lumina.ui.platform

import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * GAP-05(b): staging hygiene — the 24h stale purge keeps fresh staged files
 * while deleting leftovers from previous runs, and [deleteStagedTransfer]
 * cleans up a finished transfer's staged file.
 */
class FileTransferStagingPurgeTest {
    @Test
    fun purgeRemovesOnlyFilesOlderThanCutoff() {
        val directory = Files.createTempDirectory("lumina-staging").toString().toPath()
        val fileSystem = FileSystem.SYSTEM
        val stale = directory / "lumina_drop_old.bin"
        val fresh = directory / "lumina_drop_new.bin"
        fileSystem.write(stale) { write(ByteArray(4)) }
        fileSystem.write(fresh) { write(ByteArray(4)) }
        Files.setLastModifiedTime(
            java.nio.file.Path.of(stale.toString()),
            FileTime.fromMillis(System.currentTimeMillis() - 25.hours.inWholeMilliseconds),
        )

        purgeStaleFilesIn(directory, maxAgeMs = 24.hours.inWholeMilliseconds)

        assertFalse(fileSystem.exists(stale))
        assertTrue(fileSystem.exists(fresh))
    }

    @Test
    fun purgeTreatsMissingDirectoryAsNoOp() {
        purgeStaleFilesIn("/nonexistent-lumina-staging".toPath(), maxAgeMs = 24.hours.inWholeMilliseconds)
    }

    @Test
    fun deleteStagedTransferRemovesFileAndTreatsMissingPathAsGone() {
        val directory = Files.createTempDirectory("lumina-staging").toString().toPath()
        val fileSystem = FileSystem.SYSTEM
        val staged = directory / "lumina_clipboard_photo.png"
        fileSystem.write(staged) { write(ByteArray(4)) }

        assertTrue(deleteStagedTransfer(staged.toString()))
        assertFalse(fileSystem.exists(staged))
        assertTrue(deleteStagedTransfer((directory / "already-gone.bin").toString()))
    }
}
