package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_review_interrupted_saves
import com.lumina.ui.text.assertText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Fresh common owner over genuine synced/atomically replaced disk bytes + actual Java
 * document copy. Not an OS picker/Binder/physical process-kill or SDK AtomicFile run.
 */
class ReceivedSaveIntentJournalTest {
    @Test
    fun freshInstanceRecoversActualCommittedPickerIntentWithoutSourceAuthority() = fixture { root ->
        val disk = DiskStore(root.resolve("private-journal"))
        runBlocking { ReceivedSaveIntentJournal(disk).begin(id(1), "../report\n.txt") }
        val actualBytes = Files.readAllBytes(disk.base)
        val fresh = runBlocking { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() }
        assertEquals(listOf(ReceivedSaveIntentNotice(id(1), "report.txt", false)), fresh)
        val text = actualBytes.decodeToString()
        assertFalse(text.contains("../") || text.contains("content://") || text.contains("received-") || text.contains("source"))
        assertTrue(Files.isRegularFile(disk.base, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun freshSelectionAndCorrelatedLateResultNeverAcquireWriterAuthority() = fixture { root ->
        val source = root.resolve("authentic-source.bin")
        Files.writeString(source, "original authenticated data")
        val chosen = root.resolve("user-document.bin")
        Files.writeString(chosen, "independent provider/user bytes")
        val disk = DiskStore(root.resolve("private-journal"))
        runBlocking { ReceivedSaveIntentJournal(disk).begin(id(1), "document.bin") }
        val fresh = ReceivedSaveIntentJournal(DiskStore(disk.root))
        runBlocking {
            assertTrue(fresh.markDestinationChosen(id(1)))
            fresh.cancelUnselected(id(1))
        }
        val afterSelection = Files.readAllBytes(disk.base)
        runBlocking { assertFalse(fresh.markDestinationChosen(id(2))) }
        assertContentEquals(afterSelection, Files.readAllBytes(disk.base), "uncorrelated result cannot change a saved intent")
        assertEquals(
            listOf(ReceivedSaveIntentNotice(id(1), "document.bin", true)),
            runBlocking {
                ReceivedSaveIntentJournal(DiskStore(disk.root)).notices()
            },
        )
        assertEquals("original authenticated data", Files.readString(source))
        assertEquals("independent provider/user bytes", Files.readString(chosen))
    }

    @Test
    fun interruptedRealPartialCopyAndNoticeDismissalPreserveForeignReplacement() = fixture { root ->
        val bytes = ByteArray(150_031) { 6 }
        val original = root.resolve("original.bin")
        Files.write(original, bytes)
        val chosen = root.resolve("provider-locator.bin")
        val disk = DiskStore(root.resolve("private-journal"))
        val closedIn = AtomicInteger()
        val closedOut = AtomicInteger()
        val copy = ReceivedDocumentSaveCopy()
        var cause: Exception? = null
        runBlocking {
            val journal = ReceivedSaveIntentJournal(disk)
            journal.begin(id(1), "received.bin")
            assertTrue(journal.markDestinationChosen(id(1)))
            try {
                copy.copy(input(original, closedIn), output(chosen, closedOut), bytes.size.toLong(), {
                    validate(original, bytes.size.toLong())
                }) { copied ->
                    if (copied < bytes.size) throw CancellationException("actual partial document boundary")
                }
            } catch (failure: Exception) {
                cause = failure
            }
        }
        val partial = root.resolve("closed-original-partial.bin")
        Files.move(chosen, partial)
        val foreign = "user replaced the destination after process interruption".encodeToByteArray()
        Files.write(chosen, foreign)
        val fresh = ReceivedSaveIntentJournal(DiskStore(disk.root))
        val recovered = runBlocking { fresh.notices() }
        runBlocking { fresh.acknowledge(id(1)) }
        assertTrue(cause is CancellationException)
        assertTrue(copy.interruptionOutcome(cause!!).isFailure)
        assertEquals(1, closedIn.get())
        assertEquals(1, closedOut.get())
        assertEquals(listOf(ReceivedSaveIntentNotice(id(1), "received.bin", true)), recovered)
        assertTrue(runBlocking { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() }.isEmpty())
        assertContentEquals(foreign, Files.readAllBytes(chosen))
        assertContentEquals(bytes, Files.readAllBytes(original))
        val prefix = Files.readAllBytes(partial)
        assertTrue(prefix.isNotEmpty() && prefix.size < bytes.size)
        assertContentEquals(bytes.copyOf(prefix.size), prefix)
    }

    @Test
    fun allBytesWithoutSuccessfulOutputCloseRemainInterruptedIncludingZeroBytes() = fixture { root ->
        for ((index, bytes) in listOf(byteArrayOf(), ByteArray(150_031) { 8 }).withIndex()) {
            val original = root.resolve("original-$index.bin")
            Files.write(original, bytes)
            val chosen = root.resolve("unconfirmed-$index.bin")
            val disk = DiskStore(root.resolve("journal-$index"))
            val closedIn = AtomicInteger()
            val closedOut = AtomicInteger()
            val copy = ReceivedDocumentSaveCopy()
            var cause: Exception? = null
            runBlocking {
                val journal = ReceivedSaveIntentJournal(disk)
                journal.begin(id(1), "received.bin")
                journal.markDestinationChosen(id(1))
                try {
                    copy.copy(
                        input(original, closedIn),
                        output(chosen, closedOut, failAfterClose = true),
                        bytes.size.toLong(),
                        { validate(original, bytes.size.toLong()) },
                        {},
                    )
                } catch (failure: Exception) {
                    cause = failure
                }
            }
            val fresh = runBlocking { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() }
            assertTrue(cause is IOException)
            assertTrue(copy.interruptionOutcome(cause!!).isFailure)
            assertEquals(1, closedIn.get())
            assertEquals(1, closedOut.get())
            assertEquals(listOf(ReceivedSaveIntentNotice(id(1), "received.bin", true)), fresh)
            assertContentEquals(bytes, Files.readAllBytes(chosen))
            assertContentEquals(bytes, Files.readAllBytes(original))
        }
    }

    @Test
    fun realSuccessfulCloseWithJournalPublishFailurePreservesSavedBytesAndUncertainty() = fixture { root ->
        val bytes = ByteArray(150_031) { (it % 239).toByte() }
        val original = root.resolve("original.bin")
        Files.write(original, bytes)
        val chosen = root.resolve("completed.bin")
        val disk = DiskStore(root.resolve("private-journal"))
        val journal = ReceivedSaveIntentJournal(disk)
        runBlocking {
            journal.begin(id(1), "received.bin")
            journal.markDestinationChosen(id(1))
        }
        val before = Files.readAllBytes(disk.base)
        disk.failAfterActualSyncedWriteBeforePublication = true
        val copy = ReceivedDocumentSaveCopy { journal.acknowledge(id(1)) }
        val closedIn = AtomicInteger()
        val closedOut = AtomicInteger()
        var cause: Exception? = null
        runBlocking {
            try {
                copy.copy(
                    input(original, closedIn),
                    output(chosen, closedOut),
                    bytes.size.toLong(),
                    { validate(original, bytes.size.toLong()) },
                    {},
                )
            } catch (failure: Exception) {
                cause = failure
            }
        }
        val fresh = runBlocking { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() }
        assertTrue(cause is IOException)
        assertTrue(disk.failedSyncedReplacement.get() > 0)
        assertEquals(1, closedIn.get())
        assertEquals(1, closedOut.get())
        assertEquals(ReceivedFileExportOutcome.Saved, copy.interruptionOutcome(cause!!).getOrThrow())
        assertContentEquals(before, Files.readAllBytes(disk.base))
        assertEquals(listOf(ReceivedSaveIntentNotice(id(1), "received.bin", true)), fresh)
        assertContentEquals(bytes, Files.readAllBytes(chosen))
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    @Test
    fun realClosedCopyRetiresOnlyItsNoticeEvenWhenLaterSourceCloseFails() = fixture { root ->
        val bytes = "authentic exact closed document".encodeToByteArray()
        val original = root.resolve("original.bin")
        Files.write(original, bytes)
        val chosen = root.resolve("completed.bin")
        val other = root.resolve("unrelated.bin")
        Files.writeString(other, "unrelated bytes")
        val disk = DiskStore(root.resolve("private-journal"))
        val journal = ReceivedSaveIntentJournal(disk)
        runBlocking {
            journal.begin(id(1), "first.bin")
            journal.markDestinationChosen(id(1))
            journal.begin(id(2), "second.bin")
            journal.markDestinationChosen(id(2))
        }
        val copy = ReceivedDocumentSaveCopy { journal.acknowledge(id(1)) }
        val closedIn = AtomicInteger()
        val closedOut = AtomicInteger()
        var cause: Exception? = null
        runBlocking {
            try {
                copy.copy(
                    input(original, closedIn, failAfterClose = true),
                    output(chosen, closedOut),
                    bytes.size.toLong(),
                    { validate(original, bytes.size.toLong()) },
                    {},
                )
            } catch (failure: Exception) {
                cause = failure
            }
        }
        val fresh = runBlocking { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() }
        assertTrue(cause is IOException)
        assertEquals(1, closedIn.get())
        assertEquals(1, closedOut.get())
        assertEquals(ReceivedFileExportOutcome.Saved, copy.interruptionOutcome(cause!!).getOrThrow())
        assertEquals(listOf(ReceivedSaveIntentNotice(id(2), "second.bin", true)), fresh)
        assertContentEquals(bytes, Files.readAllBytes(chosen))
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertEquals("unrelated bytes", Files.readString(other))
    }

    @Test
    fun failedBeginOrSelectedCommitPreventsAnyActualExternalCopy() = fixture { root ->
        val original = root.resolve("original.bin")
        Files.writeString(original, "authentic source")
        val chosen = root.resolve("chosen.bin")
        Files.writeString(chosen, "prior independent document")
        val disk = DiskStore(root.resolve("private-journal"))
        val journal = ReceivedSaveIntentJournal(disk)
        val closedIn = AtomicInteger()
        val closedOut = AtomicInteger()
        suspend fun copyOnlyAfterGate(gate: suspend () -> Unit) {
            gate()
            // This is the real direct writer; unexpected gate success truncates/writes
            // the actual chosen fixture document and makes byte/ownership checks fail.
            ReceivedDocumentSaveCopy().copy(
                input(original, closedIn),
                output(chosen, closedOut),
                Files.size(original),
                { validate(original, Files.size(original)) },
                {},
            )
        }
        disk.failAfterActualSyncedWriteBeforePublication = true
        runBlocking { expectFailure { copyOnlyAfterGate { journal.begin(id(1), "received.bin") } } }
        assertTrue(runBlocking { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() }.isEmpty())
        runBlocking {
            expectFailure {
                copyOnlyAfterGate { check(journal.markDestinationChosen(id(1))) { "Missing notice cannot authorize copy." } }
            }
        }
        disk.failAfterActualSyncedWriteBeforePublication = false
        runBlocking { journal.begin(id(1), "received.bin") }
        disk.failAfterActualSyncedWriteBeforePublication = true
        runBlocking { expectFailure { copyOnlyAfterGate { check(journal.markDestinationChosen(id(1))) } } }
        assertEquals(
            listOf(ReceivedSaveIntentNotice(id(1), "received.bin", false)),
            runBlocking {
                ReceivedSaveIntentJournal(DiskStore(disk.root)).notices()
            },
        )
        assertEquals(0, closedIn.get())
        assertEquals(0, closedOut.get(), "failed/missing notice gates cannot acquire the actual destination writer")
        assertEquals("authentic source", Files.readString(original))
        assertEquals("prior independent document", Files.readString(chosen))
        // Android awaits the same transitions before opening an output. This validates
        // the actual common failure gate and writer consequence, not the OS launcher.
    }

    @Test
    fun freshInstanceRejectsTornFutureOversizedAndLinkedMetadataWithoutDocumentMutation() = fixture { root ->
        val original = root.resolve("original.bin")
        Files.writeString(original, "authentic source")
        val chosen = root.resolve("chosen.bin")
        Files.writeString(chosen, "independent document")
        val disk = DiskStore(root.resolve("private-journal"))
        runBlocking { ReceivedSaveIntentJournal(disk).begin(id(1), "received.bin") }
        val committed = Files.readAllBytes(disk.base)
        Files.write(disk.root.resolve("journal.json.new"), "torn uncommitted replacement".encodeToByteArray())
        assertEquals(1, runBlocking { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() }.size)
        for (invalid in listOf(
            "{".encodeToByteArray(),
            "{\"version\":2,\"entries\":[]}".encodeToByteArray(),
            byteArrayOf(0xff.toByte()),
            ByteArray(MAX_RECEIVED_SAVE_JOURNAL_BYTES + 1) { 1 },
        )) {
            Files.write(disk.base, invalid)
            runBlocking {
                val fresh = ReceivedSaveIntentJournal(DiskStore(disk.root))
                expectFailure { fresh.notices() }
                expectFailure { fresh.begin(id(2), "next.bin") }
            }
            assertContentEquals(invalid, Files.readAllBytes(disk.base))
        }
        Files.write(disk.base, committed)
        val held = disk.root.resolve("owned-original.json")
        Files.move(disk.base, held)
        Files.createSymbolicLink(disk.base, chosen)
        runBlocking { expectFailure { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() } }
        assertContentEquals(committed, Files.readAllBytes(held))
        assertEquals("authentic source", Files.readString(original))
        assertEquals("independent document", Files.readString(chosen))
    }

    @Test
    fun serializedActualDiskTransitionsRemainBoundedWithoutEvictingNotices() = fixture { root ->
        val disk = DiskStore(root.resolve("private-journal"))
        val owner = ReceivedSaveIntentJournal(disk)
        runBlocking {
            coroutineScope {
                (1..MAX_RECEIVED_SAVE_INTENTS).map { index -> async { owner.begin(id(index), "file-$index.bin") } }.awaitAll()
            }
        }
        val before = Files.readAllBytes(disk.base)
        val rejected = runBlocking { runCatching { owner.begin(id(MAX_RECEIVED_SAVE_INTENTS + 1), "extra.bin") }.exceptionOrNull() }
        val fresh = runBlocking { ReceivedSaveIntentJournal(DiskStore(disk.root)).notices() }
        assertTrue(rejected is ReceivedFileExportFailure)
        assertText(Res.string.pio_review_interrupted_saves, (rejected as? ReceivedFileExportFailure)?.text)
        assertContentEquals(before, Files.readAllBytes(disk.base))
        assertEquals((1..MAX_RECEIVED_SAVE_INTENTS).map(::id).toSet(), fresh.map { it.id }.toSet())
        assertEquals(MAX_RECEIVED_SAVE_INTENTS, fresh.size)
    }

    /** Test-only actual Java disk replacement; does not substitute for Android AtomicFile gates. */
    private class DiskStore(val root: Path) : ReceivedSaveIntentStore {
        val base: Path = root.resolve("journal.json")
        var failAfterActualSyncedWriteBeforePublication = false
        val failedSyncedReplacement = AtomicInteger()
        init {
            Files.createDirectories(root)
        }
        override fun read(): ByteArray? {
            check(!Files.isSymbolicLink(root) && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            if (Files.notExists(base, LinkOption.NOFOLLOW_LINKS)) return null
            check(Files.isRegularFile(base, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(base))
            check(Files.size(base) <= MAX_RECEIVED_SAVE_JOURNAL_BYTES)
            return FileInputStream(base.toFile()).use { input ->
                val buffer = ByteArray(MAX_RECEIVED_SAVE_JOURNAL_BYTES + 1)
                var total = 0
                while (total < buffer.size) {
                    val count = input.read(buffer, total, buffer.size - total)
                    if (count < 0) break
                    total += count
                }
                check(total <= MAX_RECEIVED_SAVE_JOURNAL_BYTES)
                buffer.copyOf(total)
            }
        }
        override fun replace(bytes: ByteArray) {
            check(bytes.size <= MAX_RECEIVED_SAVE_JOURNAL_BYTES)
            check(!Files.isSymbolicLink(root) && Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            val temporary = Files.createTempFile(root, "owned-journal-", ".new")
            try {
                FileOutputStream(temporary.toFile()).use { output ->
                    output.write(bytes)
                    output.fd.sync()
                }
                if (failAfterActualSyncedWriteBeforePublication) {
                    failedSyncedReplacement.incrementAndGet()
                    throw IOException("actual synced replacement intentionally stopped before publication")
                }
                Files.move(temporary, base, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                check(read()?.contentEquals(bytes) == true)
            } finally {
                Files.deleteIfExists(temporary)
            }
        }
    }
    private fun input(path: Path, closed: AtomicInteger, failAfterClose: Boolean = false): ReceivedDocumentInput {
        val stream = FileInputStream(path.toFile())
        return object : ReceivedDocumentInput {
            override fun read(buffer: ByteArray): Int = stream.read(buffer)
            override fun close() {
                stream.close()
                closed.incrementAndGet()
                if (failAfterClose) throw IOException("actual source close completed, then failed")
            }
        }
    }
    private fun output(path: Path, closed: AtomicInteger, failAfterClose: Boolean = false): ReceivedDocumentOutput {
        val stream = FileOutputStream(path.toFile())
        return object : ReceivedDocumentOutput {
            override fun write(buffer: ByteArray, offset: Int, count: Int) = stream.write(buffer, offset, count)
            override fun flush() = stream.flush()
            override fun close() {
                stream.close()
                closed.incrementAndGet()
                if (failAfterClose) throw IOException("actual output close is unconfirmed")
            }
        }
    }
    private suspend fun expectFailure(block: suspend () -> Unit): Throwable =
        runCatching { block() }.exceptionOrNull() ?: error("Expected controlled failure")
    private fun validate(path: Path, size: Long) {
        check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == size)
    }
    private fun id(index: Int) = "00000000-0000-0000-0000-${index.toString().padStart(12, '0')}"
    private fun fixture(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("lumina-save-journal-")
        try {
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
