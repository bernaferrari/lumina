package com.lumina.ui.platform

import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** The stale purge recognizes owned task manifests and preserves fresh or original files. */
class FileTransferStagingPurgeTest {
    @Test
    fun purgeRemovesOnlyOwnedTasksOlderThanCutoff() = runBlocking {
        val directory = Files.createTempDirectory("lumina-staging").toString().toPath()
        val fs = FileSystem.SYSTEM
        try {
            val stale = stageTransfer("drop", "old.bin", directory) { fs.write(it) { write(ByteArray(4)) } }.getOrThrow().toPath()
            val fresh = stageTransfer("drop", "new.bin", directory) { fs.write(it) { write(ByteArray(4)) } }.getOrThrow().toPath()
            val original = directory / "lumina_drop_original.bin"
            fs.write(original) { writeUtf8("keep") }
            for (path in listOf(stale.parent!!, original)) {
                Files.setLastModifiedTime(
                    java.nio.file.Path.of(path.toString()),
                    FileTime.fromMillis(System.currentTimeMillis() - 25.hours.inWholeMilliseconds),
                )
            }
            purgeStaleFilesIn(directory, maxAgeMs = 24.hours.inWholeMilliseconds)
            assertFalse(fs.exists(stale))
            assertFalse(fs.exists(stale.parent!!))
            assertTrue(fs.exists(fresh))
            assertEquals("keep", fs.read(original) { readUtf8() })
            discardUnclaimedStagedTransfer(stale.toString())
            discardUnclaimedStagedTransfer(fresh.toString())
        } finally {
            fs.deleteRecursively(directory)
        }
    }

    @Test
    fun purgeTreatsMissingDirectoryAsNoOp() {
        purgeStaleFilesIn("/nonexistent-lumina-staging".toPath(), maxAgeMs = 24.hours.inWholeMilliseconds)
    }

    @Test
    fun releaseRemovesOnlyMintedFileAndTreatsItsMissingFileAsGone() = runBlocking {
        val directory = Files.createTempDirectory("lumina-staging").toString().toPath()
        val fs = FileSystem.SYSTEM
        try {
            val path = stageTransfer("clipboard", "photo.png", directory) { fs.write(it) { write(ByteArray(4)) } }.getOrThrow()
            val lease = assertNotNull(claimStagedTransfer(path))
            fs.delete(lease.path)
            assertTrue(releaseStagedTransfer(lease))
            assertFalse(fs.exists(lease.directory))
            val original = directory / "original.png"
            fs.write(original) { write(ByteArray(4)) }
            discardUnclaimedStagedTransfer(original.toString())
            assertTrue(fs.exists(original))
        } finally {
            fs.deleteRecursively(directory)
        }
    }
}
