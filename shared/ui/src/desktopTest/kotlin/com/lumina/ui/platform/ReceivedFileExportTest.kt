package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedFileSource
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.viewmodel.interruptFileTransfers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okio.Path.Companion.toPath
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Genuine disk copying/lifecycle checks. Native receipt authority is tested in Rust, not faked here. */
class ReceivedFileExportTest {
    @Test
    fun exactBytesAndZeroByteFileReachConsumerOnlyAfterValidatedPreparation() = fixture { root ->
        for (size in listOf(150_031, 0)) {
            val bytes = ByteArray(size) { ((it * 29) % 256).toByte() }
            val original = root.resolve("original-$size.bin")
            Files.write(original, bytes)
            val source = FileSource(original, "../../private.txt")
            var presented: ReceivedFileExportLease? = null
            val result = runBlocking {
                exportReceivedFileSnapshot(source, { true }, present = { lease ->
                    validateReceivedExport(lease)
                    assertContentEquals(bytes, Files.readAllBytes(Path.of(lease.path.toString())))
                    assertEquals("private.txt", lease.path.name)
                    presented = lease
                    Result.success(ReceivedFileExportOutcome.Saved)
                }, directory = root.resolve("exports").toString().toPath())
            }
            assertEquals(ReceivedFileExportOutcome.Saved, result.getOrThrow())
            assertEquals(1, source.closeCalls)
            assertTrue(source.requests.all { it == 65_536 })
            assertTrue(source.validationCalls >= 2)
            assertFalse(Files.exists(Path.of(presented!!.path.toString())))
            assertContentEquals(bytes, Files.readAllBytes(original), "Cleanup never deletes the original receive")
        }
    }

    @Test
    fun reservedOwnerMarkerFilenameNeverOverwritesReceivedPayload() = fixture { root ->
        for (name in listOf(".lumina-received-export-owner", ".LUMINA-RECEIVED-EXPORT-OWNER")) {
            // Equal length also catches size-only validation accepting the overwritten marker bytes.
            val bytes = ByteArray(name.length) { 7 }
            val original = root.resolve("original-${name.hashCode()}.bin")
            Files.write(original, bytes)
            val result = runBlocking {
                exportReceivedFileSnapshot(FileSource(original, name), { true }, present = { lease ->
                    validateReceivedExport(lease)
                    assertEquals("received.bin", lease.path.name)
                    assertContentEquals(bytes, Files.readAllBytes(Path.of(lease.path.toString())))
                    Result.success(ReceivedFileExportOutcome.Saved)
                }, directory = root.resolve("exports").toString().toPath())
            }
            assertEquals(ReceivedFileExportOutcome.Saved, result.getOrThrow())
            assertContentEquals(bytes, Files.readAllBytes(original))
        }
    }

    @Test
    fun cacheExpiryPreservesActiveNativeReaderUntilItsOwnCompletion() = fixture { root ->
        val original = root.resolve("original.txt")
        Files.writeString(original, "data")
        val directory = root.resolve("exports")
        val first = runBlocking { stageReceivedFileForExport(FileSource(original), { true }, directory.toString().toPath()).getOrThrow() }
        runBlocking {
            beginReceivedExportReading(first)
            retireReceivedExport(first)
        }
        Files.setLastModifiedTime(Path.of(first.directory.toString()), java.nio.file.attribute.FileTime.fromMillis(0))
        val next = runBlocking { stageReceivedFileForExport(FileSource(original), { true }, directory.toString().toPath()).getOrThrow() }
        assertEquals("data", Files.readString(Path.of(first.path.toString())))
        runBlocking {
            retireReceivedExport(next)
            finishReceivedExportReading(first)
        }
        assertFalse(Files.exists(Path.of(first.path.toString())))
        assertEquals("data", Files.readString(original))
    }

    @Test
    fun cancellationDuringPreparationClosesReaderAndRemovesOnlyItsPartialCopy() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { 7 }
        Files.write(original, bytes)
        val exports = root.resolve("exports")
        val source = FileSource(original, onRead = { if (it == 2) throw CancellationException("fixture cancellation") })
        assertFailsWith<CancellationException> {
            runBlocking {
                exportReceivedFileSnapshot(source, {
                    true
                }, present = { error("Cancelled preparation must not open a picker") }, directory = exports.toString().toPath())
            }
        }
        assertEquals(1, source.closeCalls)
        assertTrue(Files.list(exports).use { it.count() == 0L })
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    @Test
    fun changedOwnerAndReadFailureNeverOpenConsumerOrLeavePartialFiles() = fixture { root ->
        val original = root.resolve("original.bin")
        val bytes = ByteArray(150_031) { 5 }
        Files.write(original, bytes)
        val exports = root.resolve("exports")
        var current = true
        var presentations = 0
        val stale = FileSource(original, onRead = { if (it == 2) current = false })
        val staleResult = runBlocking {
            exportReceivedFileSnapshot(stale, { current }, present = {
                presentations++
                Result.success(ReceivedFileExportOutcome.Saved)
            }, directory = exports.toString().toPath())
        }
        assertTrue(staleResult.isFailure)
        val unreadable = FileSource(original, onRead = { if (it == 2) throw IOException("fixture source read failed") })
        val failed = runBlocking {
            exportReceivedFileSnapshot(unreadable, { true }, present = {
                presentations++
                Result.success(ReceivedFileExportOutcome.Saved)
            }, directory = exports.toString().toPath())
        }
        assertTrue(failed.isFailure)
        assertEquals(0, presentations)
        assertEquals(1, stale.closeCalls)
        assertEquals(1, unreadable.closeCalls)
        assertTrue(Files.list(exports).use { it.count() == 0L })
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    @Test
    fun foreignLeaseCannotBeValidatedOrUsedToDeleteAnExistingFile() = fixture { root ->
        val foreign = root.resolve("foreign.txt")
        Files.writeString(foreign, "keep")
        val forged = ReceivedFileExportLease(foreign.toString().toPath(), root.toString().toPath(), 4)
        assertFailsWith<IllegalStateException> { runBlocking { validateReceivedExport(forged) } }
        runBlocking { retireReceivedExport(forged) }
        assertEquals("keep", Files.readString(foreign))
    }

    @Test
    fun nativeCopyLeasePreservesSnapshotUntilCompletionAfterCoroutineRetirement() = fixture { root ->
        val original = root.resolve("original.txt")
        Files.writeString(original, "data")
        val lease =
            runBlocking {
                stageReceivedFileForExport(FileSource(original), { true }, root.resolve("exports").toString().toPath()).getOrThrow()
            }
        runBlocking {
            beginReceivedExportReading(lease)
            retireReceivedExport(lease)
        }
        assertEquals("data", Files.readString(Path.of(lease.path.toString())))
        runBlocking { finishReceivedExportReading(lease) }
        assertFalse(Files.exists(Path.of(lease.path.toString())))
        assertEquals("data", Files.readString(original))
    }

    @Test
    fun nativeShareHandoffKeepsSnapshotWithoutReportingSavedOrExposingOriginalPath() = fixture { root ->
        val original = root.resolve("original.txt")
        Files.writeString(original, "data")
        var shared: ReceivedFileExportLease? = null
        val result = runBlocking {
            exportReceivedFileSnapshot(FileSource(original), { true }, present = {
                shared = it
                Result.success(ReceivedFileExportOutcome.HandedOff)
            }, directory = root.resolve("exports").toString().toPath())
        }
        assertEquals(ReceivedFileExportOutcome.HandedOff, result.getOrThrow())
        assertEquals("data", Files.readString(Path.of(shared!!.path.toString())))
        assertTrue(Path.of(shared!!.path.toString()).startsWith(root.resolve("exports").toRealPath()))
        assertEquals("data", Files.readString(original))
    }

    @Test
    fun acknowledgedNativeShareSurvivesCancelledCallerBeforeOutcomeDelivery() = fixture { root ->
        val original = root.resolve("original.txt")
        Files.writeString(original, "data")
        val lease =
            runBlocking {
                stageReceivedFileForExport(FileSource(original), { true }, root.resolve("exports").toString().toPath()).getOrThrow()
            }
        runBlocking {
            beginReceivedExportReading(lease)
            // The native chooser has launched, but its continuation has not delivered HandedOff.
            markReceivedExportHandedOff(lease)
            retireReceivedExport(lease, keepForShareReader = false)
            finishReceivedExportReading(lease)
        }
        assertEquals("data", Files.readString(Path.of(lease.path.toString())))
        assertEquals("data", Files.readString(original))
    }

    @Test
    fun symlinkReplacementOfPreparedSnapshotRejectsConsumerAndPreservesTarget() = fixture { root ->
        val original = root.resolve("original.txt")
        Files.writeString(original, "data")
        val lease =
            runBlocking {
                stageReceivedFileForExport(FileSource(original), { true }, root.resolve("exports").toString().toPath()).getOrThrow()
            }
        val path = Path.of(lease.path.toString())
        Files.delete(path)
        Files.createSymbolicLink(path, original)
        assertFailsWith<IllegalStateException> { runBlocking { validateReceivedExport(lease) } }
        runBlocking { retireReceivedExport(lease) }
        assertEquals("data", Files.readString(original))
    }

    @Test
    fun completedDownloadRemainsSaveableWhileConnectionRetiresDuringPreparation() = fixture { root ->
        val original = root.resolve("internal-id_storage.bin")
        val bytes = ByteArray(150_000) { (it % 251).toByte() }
        Files.write(original, bytes)
        val token = "received-" + "af".repeat(32)
        var history = listOf(
            FileTransferProgress(
                "collision",
                bytes.size.toLong(),
                bytes.size.toLong(),
                FileTransferState.Completed,
                direction = TransferDirection.DOWNLOAD,
                fileName = "Résumé notes.txt",
                receivedFileToken = token,
            ),
        )
        val source = FileSource(original, "Résumé notes.txt") { history = interruptFileTransfers(history) }
        val result = runBlocking {
            exportReceivedFileSnapshot(source, { history.any { it.receivedFileToken == token } }, present = { lease ->
                assertEquals("Résumé notes.txt", lease.path.name)
                assertContentEquals(bytes, Files.readAllBytes(Path.of(lease.path.toString())))
                Result.success(ReceivedFileExportOutcome.Saved)
            }, directory = root.resolve("exports").toString().toPath())
        }
        assertEquals(ReceivedFileExportOutcome.Saved, result.getOrThrow())
        assertEquals(token, history.single().receivedFileToken)
        assertEquals(FileTransferState.Completed, history.single().state)
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertEquals(1, source.closeCalls)
    }

    @Test
    fun partialAndFailedTransfersNeverRetainALocalReceiptAcrossDisconnect() {
        for (state in listOf(FileTransferState.Transferring, FileTransferState.Failed, FileTransferState.Cancelled)) {
            val transfer =
                FileTransferProgress("partial", 2, 4, state, direction = TransferDirection.DOWNLOAD, receivedFileToken = "unpublished")
            val retired = interruptFileTransfers(listOf(transfer)).single()
            assertEquals(null, retired.receivedFileToken)
            assertEquals(if (state.isTerminal) state else FileTransferState.Interrupted, retired.state)
        }
    }

    @Test
    fun receivedCjkNameFitsTheCacheLeafAndKeepsItsExtension() = exportNameFixture("文".repeat(100) + ".txt")

    @Test
    fun receivedEmojiNameFitsTheCacheLeafWithoutSplittingItsCodePoints() = exportNameFixture("🍃".repeat(100) + ".pdf")

    @Test
    fun receivedLongAsciiNameKeepsItsExtension() = exportNameFixture("notes_" + "a".repeat(200) + ".jpeg")

    private fun exportNameFixture(displayName: String) = fixture { root ->
        val bytes = "authentic completed local bytes".encodeToByteArray()
        val original = root.resolve("private_storage_id.bin")
        Files.write(original, bytes)
        val source = FileSource(original, displayName)
        var presented = false
        val result = runBlocking {
            exportReceivedFileSnapshot(source, { true }, present = { lease ->
                val leaf = lease.path.name
                assertTrue(leaf.encodeToByteArray().size <= 240, "Cache filename must fit a UTF-8 byte bound")
                assertTrue(
                    leaf.endsWith("." + displayName.substringAfterLast('.')),
                    "The OS save/share picker needs the original extension",
                )
                assertEquals(leaf, leaf.encodeToByteArray().decodeToString(), "Truncation must not introduce a broken surrogate")
                assertTrue(displayName.startsWith(leaf.substringBeforeLast('.')), "The friendly stem keeps its actual Unicode")
                assertContentEquals(bytes, Files.readAllBytes(Path.of(lease.path.toString())))
                presented = true
                Result.success(ReceivedFileExportOutcome.Saved)
            }, directory = root.resolve("exports").toString().toPath())
        }
        assertEquals(ReceivedFileExportOutcome.Saved, result.getOrThrow())
        assertTrue(presented)
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertEquals(1, source.closeCalls)
    }

    @Test
    fun secondSaveKeepsActionableBusyMessageWithoutReplacingTheFirstPresentation() = fixture { root ->
        val original = root.resolve("original.txt")
        Files.writeString(original, "authentic completed bytes")
        val directory = root.resolve("exports").toString().toPath()
        runBlocking {
            val firstPresented = CompletableDeferred<ReceivedFileExportLease>()
            val finishFirst = CompletableDeferred<Unit>()
            var presenting = false
            val first = async {
                exportReceivedFileSnapshot(FileSource(original), { true }, present = { lease ->
                    receivedFileExportPresentation("Generic picker failure") {
                        requireReceivedExportPresentationAvailable(!presenting)
                        presenting = true
                        try {
                            firstPresented.complete(lease)
                            finishFirst.await()
                            Result.success(ReceivedFileExportOutcome.Saved)
                        } finally {
                            presenting = false
                        }
                    }
                }, directory = directory)
            }
            val firstLease = firstPresented.await()
            try {
                val second = exportReceivedFileSnapshot(FileSource(original), { true }, present = {
                    receivedFileExportPresentation("Generic picker failure") {
                        requireReceivedExportPresentationAvailable(!presenting)
                        error("A busy presenter must not receive a second picker")
                    }
                }, directory = directory)
                assertTrue(second.exceptionOrNull() is ReceivedFileExportFailure)
                assertEquals("Close the current Save dialog and try again.", second.exceptionOrNull()?.message)
                assertTrue(presenting)
                assertEquals("authentic completed bytes", Files.readString(Path.of(firstLease.path.toString())))
                assertEquals(1L, Files.list(root.resolve("exports")).use { it.count() }, "Second preparation is retired alone")
            } finally {
                finishFirst.complete(Unit)
            }
            assertEquals(ReceivedFileExportOutcome.Saved, first.await().getOrThrow())
            assertFalse(presenting)
        }
        assertEquals(0L, Files.list(root.resolve("exports")).use { it.count() })
        assertEquals("authentic completed bytes", Files.readString(original))
    }

    @Test
    fun onlyTypedPresentationFailuresKeepTheirMessageAndCancellationStillPropagates() {
        val known = ReceivedFileExportFailure("Return to Lumina and try Save again.")
        val preserved = runBlocking { receivedFileExportPresentation("Generic picker failure") { throw known } }
        assertSame(known, preserved.exceptionOrNull())
        val generic = IllegalStateException("Close the current Save dialog and try again.")
        val wrapped = runBlocking { receivedFileExportPresentation("Generic picker failure") { throw generic } }
        assertEquals("Generic picker failure", wrapped.exceptionOrNull()?.message)
        assertSame(generic, wrapped.exceptionOrNull()?.cause)
        assertFailsWith<CancellationException> {
            runBlocking {
                receivedFileExportPresentation("Generic picker failure") { throw CancellationException("caller left") }
            }
        }
    }

    @Test
    fun rejectedAndThrowingDestinationCleanupWarnInsteadOfReportingSilentCancellation() = fixture { root ->
        val original = root.resolve("original.txt")
        Files.writeString(original, "authentic completed bytes")
        for (cancelled in listOf(false, true)) {
            for (throws in listOf(false, true)) {
                val partial = root.resolve("partial-$cancelled-$throws.txt")
                Files.writeString(partial, "partial")
                val cause = if (cancelled) CancellationException("copy stopped") else IOException("provider write failed")
                var result: Result<ReceivedFileExportOutcome>? = null
                runBlocking {
                    completeInterruptedReceivedSave(cause, {
                        assertTrue(Files.exists(partial))
                        if (throws) throw UnsupportedOperationException("provider cannot delete")
                        false
                    }) { result = it }
                }
                val failure = result!!.exceptionOrNull()
                assertTrue(failure is ReceivedFileExportFailure)
                assertEquals(
                    "A partial file may remain in the chosen location. Remove it there before trying again.",
                    failure.message,
                )
                assertSame(cause, failure.cause)
                assertEquals("partial", Files.readString(partial))
                assertEquals("authentic completed bytes", Files.readString(original))
            }
        }
    }

    @Test
    fun confirmedDestinationCleanupPreservesCancelledOrWriteFailureOutcome() = fixture { root ->
        val original = root.resolve("original.txt")
        Files.writeString(original, "authentic completed bytes")
        for (cancelled in listOf(false, true)) {
            val partial = root.resolve("partial-$cancelled.txt")
            Files.writeString(partial, "partial")
            val cause = if (cancelled) CancellationException("copy stopped") else IOException("provider write failed")
            var result: Result<ReceivedFileExportOutcome>? = null
            runBlocking {
                completeInterruptedReceivedSave(cause, { Files.deleteIfExists(partial) }) { result = it }
            }
            if (cancelled) {
                assertEquals(ReceivedFileExportOutcome.Cancelled, result!!.getOrThrow())
            } else {
                assertTrue(result!!.exceptionOrNull() is ReceivedFileExportFailure)
                assertEquals("Couldn't save this file. Check free space and try again.", result!!.exceptionOrNull()?.message)
                assertSame(cause, result!!.exceptionOrNull()?.cause)
            }
            assertFalse(Files.exists(partial))
            assertEquals("authentic completed bytes", Files.readString(original))
        }
    }

    @Test
    fun cancelledCopyJobStillDeliversCleanupFailureToItsActiveResultConsumer() = fixture { root ->
        val partial = root.resolve("partial.txt")
        runBlocking {
            val written = CompletableDeferred<Unit>()
            val outcome = CompletableDeferred<Result<ReceivedFileExportOutcome>>()
            var cleanupFinished = false
            val copy = launch(Dispatchers.Default) {
                try {
                    Files.writeString(partial, "partial")
                    written.complete(Unit)
                    awaitCancellation()
                } catch (cancelled: CancellationException) {
                    completeInterruptedReceivedSave(cancelled, {
                        // A cancellable cleanup boundary must still run after copy.cancel().
                        yield()
                        cleanupFinished = true
                        false
                    }) { outcome.complete(it) }
                    throw cancelled
                }
            }
            written.await()
            copy.cancel()
            copy.join()
            assertTrue(copy.isCancelled)
            assertTrue(cleanupFinished)
            assertTrue(outcome.isCompleted, "Cancellation must not strand the public cleanup notice callback")
            assertTrue(outcome.await().exceptionOrNull() is ReceivedFileExportFailure)
            assertEquals(
                "A partial file may remain in the chosen location. Remove it there before trying again.",
                outcome.await().exceptionOrNull()?.message,
            )
        }
        assertEquals("partial", Files.readString(partial))
    }

    private class FileSource(
        private val path: Path,
        override val name: String = path.fileName.toString(),
        private val onRead: (Int) -> Unit = {},
    ) : ReceivedFileSource {
        override val size = Files.size(path)
        private val input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)
        var closeCalls = 0
        var validationCalls = 0
        val requests = mutableListOf<Int>()
        override fun readChunk(maxBytes: Int): ByteArray {
            requests += maxBytes
            onRead(requests.size)
            return input.readNBytes(maxBytes)
        }
        override fun validate() {
            validationCalls++
            check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == size)
        }
        override fun close() {
            closeCalls++
            input.close()
        }
    }
    private fun fixture(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("lumina-received-export-test")
        try {
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
