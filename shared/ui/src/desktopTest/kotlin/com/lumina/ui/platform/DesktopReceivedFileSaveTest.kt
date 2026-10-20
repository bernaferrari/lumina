package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedFileSource
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_temporary_file_may_remain
import com.lumina.ui.text.assertText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import org.junit.Assume.assumeTrue
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Real destination IO through the shared lease; only the OS chooser/answer boundary is supplied. */
class DesktopReceivedFileSaveTest {
    @Test
    fun savesExactUnicodeAndEmptyFilesOnlyAfterCompleteCopy() = fixture { root ->
        for (size in listOf(150_031, 0)) {
            val bytes = ByteArray(size) { ((it * 29) % 251).toByte() }
            val original = root.resolve("original-$size.bin")
            Files.write(original, bytes)
            val chosen = root.resolve("Résumé 文 🍃 $size.txt")
            val source = FileSource(original, chosen.fileName.toString())
            var chunks = 0
            val result = runBlocking {
                exportReceivedFileSnapshot(source, { true }, present = { lease ->
                    presentDesktopReceivedFileExport(lease, choose = { suggested ->
                        assertEquals(chosen.fileName.toString(), suggested)
                        chosen
                    }, confirmReplace = { error("A new file must not ask for replacement") }, copiedChunk = { copied ->
                        chunks++
                        assertFalse(EventQueue.isDispatchThread(), "Disk copying must leave the native dialog event thread")
                        assertTrue(copied <= size)
                        assertFalse(Files.exists(chosen, NOFOLLOW_LINKS), "Partial bytes must never become the destination")
                    })
                }, directory = root.resolve("exports").toString().toPath())
            }
            assertEquals(ReceivedFileExportOutcome.Saved, result.getOrThrow())
            assertContentEquals(bytes, Files.readAllBytes(chosen))
            assertContentEquals(bytes, Files.readAllBytes(original))
            assertEquals(1, source.closed)
            assertTrue(if (size == 0) chunks == 0 else chunks > 0)
            assertNoStage(root)
            assertEmpty(root.resolve("exports"))
        }
    }

    @Test
    fun cancellingChooserOrDecliningReplacementPreservesBothOriginalAndDestination() = fixture { root ->
        val original = root.resolve("original.bin")
        Files.writeString(original, "received bytes")
        val chosen = root.resolve("existing.txt")
        Files.writeString(chosen, "keep existing")
        for (cancelChooser in listOf(true, false)) {
            var prompts = 0
            val result = save(root, original, choose = { if (cancelChooser) null else chosen }, confirm = {
                prompts++
                assertEquals("existing.txt", it)
                false
            })
            assertEquals(ReceivedFileExportOutcome.Cancelled, result.getOrThrow())
            assertEquals(if (cancelChooser) 0 else 1, prompts)
            assertEquals("keep existing", Files.readString(chosen))
            assertEquals("received bytes", Files.readString(original))
            assertNoStage(root)
            assertEmpty(root.resolve("exports"))
        }
    }

    @Test
    fun explicitReplacementKeepsExistingBytesUntilTheNewCopyIsComplete() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { (it % 251).toByte() }
        Files.write(original, bytes)
        val chosen = root.resolve("replace.txt")
        Files.writeString(chosen, "old contents")
        var prompts = 0
        val result = save(root, original, { chosen }, {
            prompts++
            assertEquals("replace.txt", it)
            true
        }) {
            assertEquals("old contents", Files.readString(chosen), "Replacement cannot truncate the selected file during copy")
        }
        assertEquals(1, prompts)
        assertEquals(ReceivedFileExportOutcome.Saved, result.getOrThrow())
        assertContentEquals(bytes, Files.readAllBytes(chosen))
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertNoStage(root)
    }

    @Test
    fun cancellationAfterAnActualChunkRetiresOnlyTheOwnedPartialAndSnapshot() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { 7 }
        Files.write(original, bytes)
        val chosen = root.resolve("cancelled.txt")
        runBlocking {
            val copied = CompletableDeferred<Unit>()
            var returned = false
            val job = launch(Dispatchers.Default) {
                saveSuspending(root, original, { chosen }, { error("No overwrite") }) { count ->
                    assertTrue(count in 1L..65_536L)
                    val partial = Files.list(root).use { paths -> paths.filter { it.fileName.toString().endsWith(".part") }.toList() }
                    assertEquals(1, partial.size)
                    assertEquals(count, Files.size(partial.single()))
                    assertFalse(Files.exists(chosen, NOFOLLOW_LINKS))
                    copied.complete(Unit)
                    awaitCancellation()
                }
                returned = true
            }
            withTimeout(2_000) { copied.await() }
            withTimeout(2_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertFalse(returned, "Cancelled copying must not report Saved")
        }
        assertFalse(Files.exists(chosen, NOFOLLOW_LINKS))
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertNoStage(root)
        assertEmpty(root.resolve("exports"))
    }

    @Test
    fun newFileExistingFileAndSymlinkReplacementsDuringCopyAreRejected() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { 9 }
        Files.write(original, bytes)
        for (mode in listOf("new", "existing", "link")) {
            val chosen = root.resolve("$mode.txt")
            val victim = root.resolve("victim-$mode.txt")
            Files.writeString(victim, "foreign bytes")
            if (mode == "existing") Files.writeString(chosen, "approved old file")
            var changed = false
            val result = save(root, original, { chosen }, { true }) {
                if (!changed) {
                    changed = true
                    Files.deleteIfExists(chosen)
                    if (mode == "link") Files.createSymbolicLink(chosen, victim) else Files.writeString(chosen, "concurrent file")
                }
            }
            assertTrue(result.isFailure, "$mode must never report Saved after the selected entry changed")
            assertEquals("foreign bytes", Files.readString(victim))
            if (mode == "link") assertTrue(Files.isSymbolicLink(chosen)) else assertEquals("concurrent file", Files.readString(chosen))
            assertContentEquals(bytes, Files.readAllBytes(original))
            assertNoStage(root)
        }
    }

    @Test
    fun directoryAndSymlinkDestinationsNeverReachTheOverwritePrompt() = fixture { root ->
        val original = root.resolve("original.bin")
        Files.writeString(original, "authentic bytes")
        val directory = Files.createDirectory(root.resolve("folder"))
        val link = Files.createSymbolicLink(root.resolve("link.txt"), original)
        for (chosen in listOf(directory, link)) {
            val result = save(root, original, { chosen }, { error("A folder or link must be rejected before overwrite approval") })
            assertTrue(result.isFailure)
            assertEquals("authentic bytes", Files.readString(original))
            assertTrue(Files.isDirectory(directory, NOFOLLOW_LINKS))
            assertTrue(Files.isSymbolicLink(link))
            assertNoStage(root)
        }
    }

    @Test
    fun changedSaveParentPreservesReplacementDirectoryAndReportsRetainedTemporaryFile() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { 5 }
        Files.write(original, bytes)
        val parent = Files.createDirectory(root.resolve("selected"))
        val moved = root.resolve("moved-selected")
        var replacementStage: Path? = null
        val result = save(root, original, { parent.resolve("saved.txt") }, { error("No overwrite") }) { copied ->
            if (replacementStage == null) {
                assertTrue(copied > 0)
                val actualStage = Files.list(parent).use { it.findFirst().orElseThrow() }
                Files.move(parent, moved)
                Files.createDirectory(parent)
                replacementStage = parent.resolve(actualStage.fileName)
                Files.writeString(replacementStage, "foreign entry")
            }
        }
        assertTrue(result.isFailure)
        assertText(Res.string.pio_temporary_file_may_remain, (result.exceptionOrNull() as? ReceivedFileExportFailure)?.text)
        assertEquals("foreign entry", Files.readString(replacementStage))
        assertFalse(Files.exists(parent.resolve("saved.txt")))
        assertFalse(Files.exists(moved.resolve("saved.txt")))
        assertEquals(1L, Files.list(moved).use { it.count() })
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    @Test
    fun unreadableSaveParentAfterRealWritesReportsTheRetainedPartial() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { 12 }
        Files.write(original, bytes)
        val parent = Files.createDirectory(root.resolve("restricted"))
        assumeTrue("Requires POSIX directory permissions", Files.getFileStore(parent).supportsFileAttributeView("posix"))
        val permissions = Files.getPosixFilePermissions(parent)
        var restricted = false
        val result = try {
            save(root, original, { parent.resolve("saved.txt") }, { error("No overwrite") }) { copied ->
                if (!restricted) {
                    assertTrue(copied > 0)
                    assertEquals(1L, Files.list(parent).use { it.count() }, "A real owned stage must exist before access is denied")
                    Files.setPosixFilePermissions(parent, emptySet())
                    restricted = true
                }
            }
        } finally {
            Files.setPosixFilePermissions(parent, permissions)
        }
        assertTrue(restricted && result.isFailure)
        assertFalse(Files.exists(parent.resolve("saved.txt")))
        assertEquals(
            1L,
            Files.list(parent).use { it.count() },
            "The actual inaccessible stage must remain observable after restoring access",
        )
        assertText(Res.string.pio_temporary_file_may_remain, (result.exceptionOrNull() as? ReceivedFileExportFailure)?.text)
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertEmpty(root.resolve("exports"))
    }

    @Test
    fun actualSnapshotTruncationDuringCopyNeverCommitsOrDeletesTheOriginal() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { 3 }
        Files.write(original, bytes)
        val chosen = root.resolve("incomplete.txt")
        val result = runBlocking {
            exportReceivedFileSnapshot(FileSource(original), { true }, present = { lease ->
                var truncated = false
                presentDesktopReceivedFileExport(lease, { chosen }, { error("No overwrite") }) {
                    if (!truncated) {
                        truncated = true
                        Files.newByteChannel(Path.of(lease.path.toString()), TRUNCATE_EXISTING, WRITE).use { }
                    }
                }
            }, directory = root.resolve("exports").toString().toPath())
        }
        assertTrue(result.isFailure)
        assertFalse(Files.exists(chosen))
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertNoStage(root)
        assertEmpty(root.resolve("exports"))
    }

    @Test
    fun retiredActualLeaseDuringCopyNeverCommitsAndReleasesItsHeldSnapshot() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { 11 }
        Files.write(original, bytes)
        val chosen = root.resolve("retired.txt")
        var prepared: Path? = null
        val result = runBlocking {
            exportReceivedFileSnapshot(FileSource(original), { true }, present = { lease ->
                prepared = Path.of(lease.path.toString())
                var retired = false
                presentDesktopReceivedFileExport(lease, { chosen }, { error("No overwrite") }) {
                    if (!retired) {
                        retired = true
                        retireReceivedExport(lease)
                        assertTrue(Files.exists(prepared), "The active copy owns its snapshot until it finishes")
                    }
                }
            }, directory = root.resolve("exports").toString().toPath())
        }
        assertTrue(result.isFailure)
        assertFalse(Files.exists(chosen))
        assertFalse(Files.exists(prepared))
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertNoStage(root)
        assertEmpty(root.resolve("exports"))
    }

    @Test
    fun aForeignLeaseCannotOpenAChooserOrCopyAnArbitraryLocalFile() = fixture { root ->
        val foreign = root.resolve("foreign.txt")
        Files.writeString(foreign, "keep this file")
        val chosen = root.resolve("forbidden.txt")
        val forged = ReceivedFileExportLease(foreign.toString().toPath(), root.toString().toPath(), Files.size(foreign))
        val result = runBlocking {
            presentDesktopReceivedFileExport(forged, { error("Unminted snapshots must fail before a chooser") }, { true })
        }
        assertTrue(result.isFailure)
        assertEquals("keep this file", Files.readString(foreign))
        assertFalse(Files.exists(chosen))
        assertNoStage(root)
    }

    private fun save(
        root: Path,
        original: Path,
        choose: suspend (String) -> Path?,
        confirm: suspend (String) -> Boolean,
        copied: suspend (Long) -> Unit = {},
    ): Result<ReceivedFileExportOutcome> = runBlocking { saveSuspending(root, original, choose, confirm, copied) }

    private suspend fun saveSuspending(
        root: Path,
        original: Path,
        choose: suspend (String) -> Path?,
        confirm: suspend (String) -> Boolean,
        copied: suspend (Long) -> Unit = {},
    ): Result<ReceivedFileExportOutcome> = exportReceivedFileSnapshot(
        FileSource(original),
        { true },
        present = { presentDesktopReceivedFileExport(it, choose, confirm, copied) },
        directory = root.resolve("exports").toString().toPath(),
    )

    private class FileSource(private val path: Path, override val name: String = path.fileName.toString()) : ReceivedFileSource {
        override val size = Files.size(path)
        private val input = Files.newInputStream(path, NOFOLLOW_LINKS)
        var closed = 0
        override fun readChunk(maxBytes: Int): ByteArray = input.readNBytes(maxBytes)
        override fun validate() {
            check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == size)
        }
        override fun close() {
            closed++
            input.close()
        }
    }

    private fun assertNoStage(directory: Path) {
        assertTrue(Files.list(directory).use { it.noneMatch { path -> path.fileName.toString().startsWith(".lumina-save-") } })
    }

    private fun assertEmpty(directory: Path) {
        assertTrue(Files.list(directory).use { it.count() == 0L })
    }

    private fun fixture(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("lumina-desktop-save-test").toRealPath()
        try {
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
