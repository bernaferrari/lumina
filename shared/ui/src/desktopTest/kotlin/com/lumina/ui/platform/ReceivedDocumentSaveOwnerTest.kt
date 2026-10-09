package com.lumina.ui.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Genuine shared owner + file-backed writer + detached/rebound progress consumers.
 * This establishes the request/UI lifetime seam, not a physical Android rotation.
 */
class ReceivedDocumentSaveOwnerTest {
    @Test
    fun detachedAndReboundViewCannotCancelTheActualOwnedWriter() = fixture { root ->
        val bytes = ByteArray(150_031) { (it % 251).toByte() }
        val original = root.resolve("original.bin")
        Files.write(original, bytes)
        val chosen = root.resolve("chosen.bin")
        val inputClosed = AtomicInteger()
        val outputClosed = AtomicInteger()
        val owner = ReceivedDocumentSaveOwner(Dispatchers.Default)
        val copy = ReceivedDocumentSaveCopy()
        val paused = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val firstBinding = CompletableDeferred<Float>()
        val reboundBinding = CompletableDeferred<Float>()
        var copyFailure: Exception? = null
        runBlocking {
            val viewA = launch { owner.progress.collect { if (it > 0f) firstBinding.complete(it) } }
            val writer = owner.launch {
                try {
                    copy.copy(input(original, inputClosed), output(chosen, outputClosed), bytes.size.toLong(), {}) { copied ->
                        owner.recordProgress(copied, bytes.size.toLong())
                        if (copied < bytes.size && !paused.isCompleted) {
                            paused.complete(Unit)
                            resume.await()
                        }
                    }
                } catch (failure: Exception) {
                    copyFailure = failure
                }
            }
            var viewB: kotlinx.coroutines.Job? = null
            try {
                withTimeout(5_000) {
                    paused.await()
                    firstBinding.await()
                }
                viewA.cancelAndJoin()
                viewB = launch { owner.progress.collect { if (it > 0f) reboundBinding.complete(it) } }
                val rebound = withTimeout(5_000) { reboundBinding.await() }
                assertTrue(rebound > 0f && rebound < 1f)
                assertTrue(writer.isActive, "detaching the view cannot retire the pending request’s writer")
                resume.complete(Unit)
                withTimeout(5_000) { owner.joinAndRetire() }
            } finally {
                viewA.cancelAndJoin()
                viewB?.cancelAndJoin()
                // Diagnostic timeout never substitutes for actual writer/supervisor joining.
                owner.cancelAndJoin()
            }
        }
        assertEquals(null, copyFailure)
        assertEquals(1, inputClosed.get())
        assertEquals(1, outputClosed.get())
        assertEquals(1f, owner.progress.value)
        assertContentEquals(bytes, Files.readAllBytes(chosen))
        assertContentEquals(bytes, Files.readAllBytes(original))
        assertEquals(ReceivedFileExportOutcome.Saved, copy.interruptionOutcome(CancellationException("later lifecycle event")).getOrThrow())
    }

    @Test
    fun explicitCancelStillJoinsTheActualPartialWriterAndBothResourceOwners() = fixture { root ->
        val bytes = ByteArray(150_031) { 9 }
        val original = root.resolve("original.bin")
        Files.write(original, bytes)
        val chosen = root.resolve("partial.bin")
        val inputClosed = AtomicInteger()
        val outputClosed = AtomicInteger()
        val owner = ReceivedDocumentSaveOwner(Dispatchers.Default)
        val copy = ReceivedDocumentSaveCopy()
        val paused = CompletableDeferred<Unit>()
        var cause: Exception? = null
        runBlocking {
            owner.launch {
                try {
                    copy.copy(input(original, inputClosed), output(chosen, outputClosed), bytes.size.toLong(), {}) { copied ->
                        owner.recordProgress(copied, bytes.size.toLong())
                        if (copied < bytes.size) {
                            paused.complete(Unit)
                            awaitCancellation()
                        }
                    }
                } catch (failure: Exception) {
                    cause = failure
                }
            }
            try {
                withTimeout(5_000) {
                    paused.await()
                    owner.cancelAndJoin()
                }
            } finally {
                owner.cancelAndJoin()
            }
        }
        assertTrue(cause is CancellationException)
        assertEquals(1, inputClosed.get())
        assertEquals(1, outputClosed.get())
        assertTrue(copy.interruptionOutcome(cause!!).isFailure)
        val partial = Files.readAllBytes(chosen)
        assertTrue(partial.isNotEmpty() && partial.size < bytes.size)
        assertContentEquals(bytes.copyOf(partial.size), partial)
        assertContentEquals(bytes, Files.readAllBytes(original))
    }

    private fun input(path: Path, closed: AtomicInteger): ReceivedDocumentInput {
        val stream = FileInputStream(path.toFile())
        return object : ReceivedDocumentInput {
            override fun read(buffer: ByteArray): Int = stream.read(buffer)
            override fun close() {
                stream.close()
                closed.incrementAndGet()
            }
        }
    }
    private fun output(path: Path, closed: AtomicInteger): ReceivedDocumentOutput {
        val stream = FileOutputStream(path.toFile())
        return object : ReceivedDocumentOutput {
            override fun write(buffer: ByteArray, offset: Int, count: Int) = stream.write(buffer, offset, count)
            override fun flush() = stream.flush()
            override fun close() {
                stream.close()
                closed.incrementAndGet()
            }
        }
    }
    private fun fixture(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("lumina-document-save-owner-")
        try {
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
