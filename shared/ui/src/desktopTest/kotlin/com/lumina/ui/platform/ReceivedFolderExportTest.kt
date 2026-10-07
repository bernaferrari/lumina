package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedFolderSave
import com.lumina.engine.files.ReceivedFolderSource
import com.lumina.engine.protocol.FolderConfirmation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Actual common exporter + owned coroutine/FS adapter. Rust separately proves native authenticated receipt/export safety. */
class ReceivedFolderExportTest {
    private class HeldRenameSource(val parent: Path, val pauseAfterRename: Boolean) : ReceivedFolderSource {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val open = AtomicBoolean(true)
        val closed = AtomicInteger()
        val returned = AtomicBoolean(false)
        override val name = "旅行 📁"
        override val size = 17L
        override fun validate() {
            check(open.get())
        }
        override fun close() {
            if (open.compareAndSet(true, false)) closed.incrementAndGet()
        }
        override fun saveTo(parentPath: String, folderName: String): ReceivedFolderSave {
            validate()
            assertEquals(parent.toString(), parentPath)
            assertEquals(name, folderName)
            val owned = Files.createTempDirectory(parent, ".owned-save-")
            val child = owned.resolve("actual ü.txt")
            var published = false
            try {
                Files.writeString(child, "real saved bytes")
                if (!pauseAfterRename) {
                    entered.complete(Unit)
                    check(release.await(3, TimeUnit.SECONDS))
                    validate()
                }
                Files.move(owned, parent.resolve(name), ATOMIC_MOVE)
                published = true
                if (pauseAfterRename) {
                    entered.complete(Unit)
                    check(release.await(3, TimeUnit.SECONDS))
                }
                return ReceivedFolderSave(parent.resolve(name).toString(), FolderConfirmation.Confirmed)
            } finally {
                if (!published) {
                    Files.deleteIfExists(child)
                    Files.deleteIfExists(owned)
                }
                returned.set(true)
            }
        }
    }

    @Test fun cancellationDuringOwnedIORevokesImmediatelyAndJoinsBeforeReturningWithoutPublication() = fixture { parent ->
        val source = HeldRenameSource(parent, false)
        var result: Result<ReceivedFolderExportOutcome>? = null
        runBlocking {
            val job = launch(Dispatchers.Default) {
                result = exportReceivedFolder(source, { true }, choose = { parent.toString() })
            }
            try {
                withTimeout(2_000) { source.entered.await() }
                job.cancel()
                assertFalse(source.open.get(), "The actual source admission is retired immediately")
                assertFalse(source.returned.get(), "Cancellation still owns the blocked IO")
            } finally {
                source.release.countDown()
                withTimeout(2_000) { job.cancelAndJoin() }
            }
            assertTrue(source.returned.get(), "The cancelled caller really joined its owned worker")
        }
        assertTrue(result?.getOrNull() != ReceivedFolderExportOutcome.Saved)
        assertFalse(Files.exists(parent.resolve(source.name)))
        assertEquals(0L, Files.list(parent).use { it.count() })
        assertEquals(1, source.closed.get())
    }

    @Test fun cancellationAfterActualRenameRetainsPublishedResultAcrossCancelledContextReturn() = fixture { parent ->
        val source = HeldRenameSource(parent, true)
        var result: Result<ReceivedFolderExportOutcome>? = null
        runBlocking {
            val job = launch(Dispatchers.Default) {
                result = exportReceivedFolder(source, { true }, choose = { parent.toString() })
            }
            try {
                withTimeout(2_000) { source.entered.await() }
                assertEquals("real saved bytes", Files.readString(parent.resolve(source.name).resolve("actual ü.txt")))
                job.cancel()
                assertFalse(source.open.get())
            } finally {
                source.release.countDown()
                withTimeout(2_000) { job.cancelAndJoin() }
            }
        }
        assertEquals(ReceivedFolderExportOutcome.Saved, result?.getOrThrow(), "Cancelled dispatch cannot discard genuine publication")
        assertTrue(source.returned.get())
        assertEquals("real saved bytes", Files.readString(parent.resolve(source.name).resolve("actual ü.txt")))
        assertEquals(1, source.closed.get())
    }

    @Test fun cancelledChooserDoesNotStartFilesystemSaveAndClosesAcquiredReader() = runBlocking {
        var saved = false
        var closed = false
        val source = object : ReceivedFolderSource {
            override val name = "folder"
            override val size = 0L
            override fun validate() = Unit
            override fun saveTo(parentPath: String, folderName: String): ReceivedFolderSave {
                saved = true
                error("Must not run")
            }
            override fun close() {
                closed = true
            }
        }
        assertEquals(ReceivedFolderExportOutcome.Cancelled, exportReceivedFolder(source, { true }, choose = { null }).getOrThrow())
        assertFalse(saved)
        assertTrue(closed)
    }

    private fun fixture(block: (Path) -> Unit) {
        val parent = Files.createTempDirectory("lumina-folder-export-adapter-")
        try {
            block(parent)
        } finally {
            parent.toFile().deleteRecursively()
        }
    }
}
