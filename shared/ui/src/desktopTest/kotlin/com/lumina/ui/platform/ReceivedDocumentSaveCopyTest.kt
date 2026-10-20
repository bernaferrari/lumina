package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_save_was_interrupted
import com.lumina.ui.text.assertText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Real input/output/close controls for the same copy used by Android copySnapshot.
 * These tests do not claim an OS picker/provider or physical Android process-death run.
 */
class ReceivedDocumentSaveCopyTest {
    @Test
    fun cancellationAfterActualSuccessfulDestinationClosePreservesSavedBytesAndTruth() = fixture { root ->
        val bytes = ByteArray(150_031) { ((it * 29) % 256).toByte() }
        val original = root.resolve("original.bin")
        Files.write(original, bytes)
        val destination = root.resolve("chosen-document.bin")
        val sourceClosed = AtomicInteger()
        val destinationClosed = AtomicInteger()
        val maxReadRequest = AtomicInteger()
        val maxWrite = AtomicInteger()
        val operation = ReceivedDocumentSaveCopy()
        val afterClosedProgress = CompletableDeferred<Unit>()
        val outcome = CompletableDeferred<Result<ReceivedFileExportOutcome>>()
        runBlocking {
            val writer = launch(Dispatchers.Default) {
                try {
                    operation.copy(
                        source(original, sourceClosed, maxReadRequest = maxReadRequest),
                        sink(destination, destinationClosed, maxWrite = maxWrite),
                        bytes.size.toLong(),
                        { validate(original, bytes.size.toLong()) },
                    ) { copied ->
                        if (copied == bytes.size.toLong()) {
                            // This is the actual final progress callback after real output
                            // and input close, not a fabricated completion callback.
                            afterClosedProgress.complete(Unit)
                            awaitCancellation()
                        }
                    }
                    outcome.complete(Result.success(ReceivedFileExportOutcome.Saved))
                } catch (failure: Exception) {
                    outcome.complete(operation.interruptionOutcome(failure))
                    if (failure is CancellationException) throw failure
                }
            }
            try {
                withTimeout(5_000) { afterClosedProgress.await() }
                writer.cancel()
                withTimeout(5_000) { writer.join() }
            } finally {
                // Timeout is diagnostic; actual ownership is still joined before assertions.
                writer.cancelAndJoin()
            }
        }
        assertEquals(1, destinationClosed.get())
        assertEquals(1, sourceClosed.get())
        assertEquals(65_536, maxReadRequest.get())
        assertEquals(65_536, maxWrite.get())
        assertEquals(
            ReceivedFileExportOutcome.Saved,
            runBlocking { outcome.await() }.getOrThrow(),
            "prompt cancellation after actual successful close cannot retract the completed document",
        )
        assertContentEquals(bytes, Files.readAllBytes(destination))
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    @Test
    fun sourceCloseFailureCannotEraseTheAlreadySuccessfullyClosedDestination() = fixture { root ->
        val bytes = "actual validated completed document".encodeToByteArray()
        val original = root.resolve("original.txt")
        Files.write(original, bytes)
        val destination = root.resolve("chosen.txt")
        val sourceClosed = AtomicInteger()
        val destinationClosed = AtomicInteger()
        val operation = ReceivedDocumentSaveCopy()
        var failure: Exception? = null
        runBlocking {
            try {
                operation.copy(
                    source(original, sourceClosed, failAfterClose = true),
                    sink(destination, destinationClosed),
                    bytes.size.toLong(),
                    { validate(original, bytes.size.toLong()) },
                    {},
                )
            } catch (caught: Exception) {
                failure = caught
            }
        }
        assertTrue(failure is IOException)
        assertEquals(1, sourceClosed.get())
        assertEquals(1, destinationClosed.get())
        assertEquals(ReceivedFileExportOutcome.Saved, operation.interruptionOutcome(failure!!).getOrThrow())
        assertContentEquals(bytes, Files.readAllBytes(destination))
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    @Test
    fun cancellationBeforeCopyCompletionNeverClaimsSavedOrDeletesPotentialPartialDocument() = fixture { root ->
        val bytes = ByteArray(150_031) { 7 }
        val original = root.resolve("original.bin")
        Files.write(original, bytes)
        val destination = root.resolve("partial-document.bin")
        val sourceClosed = AtomicInteger()
        val destinationClosed = AtomicInteger()
        val operation = ReceivedDocumentSaveCopy()
        var failure: Exception? = null
        runBlocking {
            try {
                operation.copy(
                    source(original, sourceClosed),
                    sink(destination, destinationClosed),
                    bytes.size.toLong(),
                    { validate(original, bytes.size.toLong()) },
                ) { copied ->
                    if (copied < bytes.size) throw CancellationException("actual partial-copy boundary")
                }
            } catch (caught: Exception) {
                failure = caught
            }
        }
        assertTrue(failure is CancellationException)
        assertEquals(1, sourceClosed.get())
        assertEquals(1, destinationClosed.get())
        val result = operation.interruptionOutcome(failure!!)
        assertTrue(result.isFailure)
        assertFalse(result.getOrNull() == ReceivedFileExportOutcome.Saved)
        assertText(Res.string.pio_save_was_interrupted, (result.exceptionOrNull() as? ReceivedFileExportFailure)?.text)
        val partial = Files.readAllBytes(destination)
        assertTrue(partial.isNotEmpty() && partial.size < bytes.size)
        assertContentEquals(bytes.copyOf(partial.size), partial)
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    @Test
    fun destinationCloseFailureNeverClaimsSavedEvenWhenAllExpectedBytesWereWritten() = fixture { root ->
        val bytes = "fully written is not successful close".encodeToByteArray()
        val original = root.resolve("original.txt")
        Files.write(original, bytes)
        val destination = root.resolve("unconfirmed.txt")
        val sourceClosed = AtomicInteger()
        val destinationClosed = AtomicInteger()
        val operation = ReceivedDocumentSaveCopy()
        var failure: Exception? = null
        runBlocking {
            try {
                operation.copy(
                    source(original, sourceClosed),
                    sink(destination, destinationClosed, failAfterClose = true),
                    bytes.size.toLong(),
                    { validate(original, bytes.size.toLong()) },
                    {},
                )
            } catch (caught: Exception) {
                failure = caught
            }
        }
        assertTrue(failure is IOException)
        assertEquals(1, sourceClosed.get())
        assertEquals(1, destinationClosed.get())
        assertTrue(operation.interruptionOutcome(failure!!).isFailure, "size/copy progress cannot manufacture Save confirmation")
        assertContentEquals(bytes, Files.readAllBytes(destination))
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    @Test
    fun interruptedWriterCannotDeleteForeignBytesNowAtTheSameDestinationLocator() = fixture { root ->
        val bytes = ByteArray(150_031) { 3 }
        val original = root.resolve("original.bin")
        Files.write(original, bytes)
        val destination = root.resolve("provider-locator.bin")
        val ownedMoved = root.resolve("original-open-document.bin")
        val foreign = "user replacement must survive".encodeToByteArray()
        val sourceClosed = AtomicInteger()
        val destinationClosed = AtomicInteger()
        val operation = ReceivedDocumentSaveCopy()
        var failure: Exception? = null
        runBlocking {
            try {
                operation.copy(
                    source(original, sourceClosed),
                    sink(destination, destinationClosed),
                    bytes.size.toLong(),
                    { validate(original, bytes.size.toLong()) },
                ) { copied ->
                    if (copied < bytes.size) {
                        // The authentic held writer keeps its original object, while
                        // the destination locator now resolves to different user bytes.
                        Files.move(destination, ownedMoved)
                        Files.write(destination, foreign)
                        throw IOException("actual destination replacement control")
                    }
                }
            } catch (caught: Exception) {
                failure = caught
            }
        }
        assertTrue(failure is IOException)
        assertEquals(1, sourceClosed.get())
        assertEquals(1, destinationClosed.get())
        assertTrue(operation.interruptionOutcome(failure!!).isFailure)
        assertContentEquals(foreign, Files.readAllBytes(destination), "URI/path equality cannot authorize destructive cleanup")
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertTrue(Files.size(ownedMoved) in 1L until bytes.size.toLong())
    }

    @Test
    fun exactCopyAndZeroByteCopyConfirmOnlyAfterBothOwnedStreamsClose() = fixture { root ->
        for (bytes in listOf(byteArrayOf(), "genuine completed copy".encodeToByteArray())) {
            val original = root.resolve("original-${bytes.size}.bin")
            Files.write(original, bytes)
            val destination = root.resolve("chosen-${bytes.size}.bin")
            val sourceClosed = AtomicInteger()
            val destinationClosed = AtomicInteger()
            val operation = ReceivedDocumentSaveCopy()
            runBlocking {
                operation.copy(
                    source(original, sourceClosed),
                    sink(destination, destinationClosed),
                    bytes.size.toLong(),
                    { validate(original, bytes.size.toLong()) },
                    {},
                )
            }
            assertEquals(1, sourceClosed.get())
            assertEquals(1, destinationClosed.get())
            assertEquals(
                ReceivedFileExportOutcome.Saved,
                operation.interruptionOutcome(CancellationException("later cancellation")).getOrThrow(),
            )
            assertContentEquals(bytes, Files.readAllBytes(destination))
            assertContentEquals(bytes, Files.readAllBytes(original))
        }
        // A malformed size still owns and closes both resources exactly once.
        val invalidOriginal = root.resolve("invalid-original.bin")
        Files.write(invalidOriginal, byteArrayOf(1))
        val invalidDestination = root.resolve("invalid-document.bin")
        val invalidInputClosed = AtomicInteger()
        val invalidOutputClosed = AtomicInteger()
        val invalid = ReceivedDocumentSaveCopy()
        var rejected: Exception? = null
        runBlocking {
            try {
                invalid.copy(source(invalidOriginal, invalidInputClosed), sink(invalidDestination, invalidOutputClosed), -1, {}, {})
            } catch (failure: Exception) {
                rejected = failure
            }
        }
        assertTrue(rejected is IllegalArgumentException)
        assertEquals(1, invalidInputClosed.get())
        assertEquals(1, invalidOutputClosed.get())
        assertTrue(invalid.interruptionOutcome(rejected!!).isFailure)
    }

    private fun source(
        path: Path,
        closed: AtomicInteger,
        failAfterClose: Boolean = false,
        maxReadRequest: AtomicInteger = AtomicInteger(),
    ): ReceivedDocumentInput {
        val stream = FileInputStream(path.toFile())
        return object : ReceivedDocumentInput {
            override fun read(buffer: ByteArray): Int {
                maxReadRequest.accumulateAndGet(buffer.size, ::maxOf)
                return stream.read(buffer)
            }
            override fun close() {
                stream.close()
                closed.incrementAndGet()
                if (failAfterClose) throw IOException("actual source descriptor was closed, then source cleanup failed")
            }
        }
    }
    private fun sink(
        path: Path,
        closed: AtomicInteger,
        failAfterClose: Boolean = false,
        maxWrite: AtomicInteger = AtomicInteger(),
    ): ReceivedDocumentOutput {
        check(Files.notExists(path))
        val stream = FileOutputStream(path.toFile())
        return object : ReceivedDocumentOutput {
            override fun write(buffer: ByteArray, offset: Int, count: Int) {
                maxWrite.accumulateAndGet(count, ::maxOf)
                stream.write(buffer, offset, count)
            }
            override fun flush() = stream.flush()
            override fun close() {
                stream.close()
                closed.incrementAndGet()
                if (failAfterClose) throw IOException("provider close could not confirm the actual written document")
            }
        }
    }
    private fun validate(path: Path, size: Long) {
        check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == size)
    }
    private fun fixture(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("lumina-document-save-copy-")
        try {
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
