package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedFileSource
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.rust.FfiException
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_couldn_t_remove_received_file
import com.lumina.ui.res.pio_couldn_t_save_this_file_try_again
import com.lumina.ui.res.pio_file_saved
import com.lumina.ui.res.pio_received_file_no_longer_available
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Production history and snapshot staging with an injected in-memory receipt authority; no native/OS claim. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReceivedFilesHistoryTest {
    @Test fun completedHistoryUsesValidatedDescriptorMetadataAndTokensAcrossHosts() = runTest {
        val receipts = Receipts()
        receipts.add("a", "original-a.txt", byteArrayOf(1, 2))
        receipts.add("b", "original-b.txt", byteArrayOf(3))
        val history = history(backgroundScope, receipts)
        history.recordCompleted("host-a", "Office", listOf(completed("a")), { true })
        history.recordCompleted("host-b", "Laptop", listOf(completed("b")), { true })
        history.recordCompleted("host-a", "Changed name", listOf(completed("a")), { true })
        history.recordCompleted(
            "host-a",
            "Office",
            listOf(
                completed("missing"),
                completed("a").copy(state = FileTransferState.WaitingForReceiver),
                completed("b").copy(direction = TransferDirection.UPLOAD),
            ),
            { true },
        )
        assertEquals(listOf("a", "b"), history.entries.value.map { it.token })
        assertEquals(listOf("Office", "Laptop"), history.entries.value.map { it.hostName })
        assertEquals(listOf("host-a", "host-b"), history.entries.value.map { it.hostId })
        assertEquals(listOf("original-a.txt", "original-b.txt"), history.entries.value.map { it.fileName })
        assertEquals(listOf(2L, 1L), history.entries.value.map { it.size }, "Wire size cannot mint local metadata")
        assertEquals(listOf("a", "b", "missing"), receipts.opened.toList())
        assertEquals(2, receipts.closed.get(), "Admission never retains an extra reader")
    }

    @Test fun historyBoundEvictsAndRevokesExactTokenWithoutDeletingOriginalBytes() = runTest {
        val receipts = Receipts()
        repeat(65) { receipts.add("token-$it", "file-$it", byteArrayOf(it.toByte())) }
        val history = history(backgroundScope, receipts)
        history.recordCompleted("a", "A", listOf(completed("token-0")), { true })
        val held = receipts.open("token-0").getOrThrow()
        history.recordCompleted("a", "A", (1..64).map { completed("token-$it") }, { true })
        assertEquals(64, history.entries.value.size)
        assertEquals("token-1", history.entries.value.first().token)
        assertEquals(listOf("token-0"), receipts.forgotten.toList())
        assertFailsWith<IllegalStateException> { held.validate() }
        held.close()
        history.recordCompleted("a", "A", (0..64).map { completed("token-$it") }, { true })
        assertEquals(
            (1..64).map {
                "token-$it"
            },
            history.entries.value.map { it.token },
            "Retired token cannot return from a repeated snapshot",
        )
        assertContentEquals(byteArrayOf(0), receipts.original("token-0"))
    }

    @Test fun oldOwnerCannotPublishAfterDescriptorAdmissionWasBlocked() = runTest {
        val receipts = Receipts().apply { add("a", "a.txt", byteArrayOf(1)) }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var current = true
        val history = ReceivedFilesHistory(backgroundScope, open = { token ->
            val source = receipts.open(token)
            entered.complete(Unit)
            release.await()
            source
        }, forget = receipts::forget, export = { _, _ -> error("Not used") })
        val record = backgroundScope.launch { history.recordCompleted("old", "Old", listOf(completed("a")), { current }) }
        entered.await()
        current = false
        release.complete(Unit)
        record.join()
        assertTrue(history.entries.value.isEmpty())
        assertEquals(1, receipts.closed.get())
    }

    @Test fun unknownDismissDoesNotRetireUnvalidatedAdmissionOrOtherHistory() = runTest {
        val receipts = Receipts().apply {
            add("a", "a.txt", byteArrayOf(1))
            add("b", "b.txt", byteArrayOf(2))
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val history = ReceivedFilesHistory(backgroundScope, open = { token ->
            val source = receipts.open(token)
            if (token == "a") {
                entered.complete(Unit)
                release.await()
            }
            source
        }, forget = receipts::forget, export = { _, _ -> error("Not used") })
        history.recordCompleted("b", "B", listOf(completed("b")), { true })
        val record = backgroundScope.launch { history.recordCompleted("a", "A", listOf(completed("a")), { true }) }
        entered.await()
        history.dismiss("unknown").join()
        history.dismiss("a").join()
        assertTrue(receipts.forgotten.isEmpty(), "Unknown/unvalidated tokens cannot revoke native receipts")
        release.complete(Unit)
        record.join()
        assertEquals(listOf("b", "a"), history.entries.value.map { it.token })
        assertEquals(2, receipts.closed.get())
    }

    @Test fun dismissalDuringValidatedAdmissionCannotRepopulateRetiredHistory() = runTest {
        val receipts = Receipts().apply { add("a", "a.txt", byteArrayOf(1)) }
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        receipts.onValidate = {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS)) { "Admission fixture timed out" }
        }
        val history = history(backgroundScope, receipts)
        val record = backgroundScope.launch { history.recordCompleted("a", "A", listOf(completed("a")), { true }) }
        try {
            entered.await()
            history.dismiss("a").join()
        } finally {
            release.countDown()
        }
        record.join()
        assertTrue(history.entries.value.isEmpty())
        assertEquals(listOf("a"), receipts.forgotten.toList())
        assertEquals(1, receipts.closed.get())
        assertContentEquals(byteArrayOf(1), receipts.original("a"))
    }

    @Test fun saveUsesActualSnapshotBytesAndOnlyConfirmedSavedOutcome() = runTest {
        val receipts = Receipts().apply { add("a", "a.txt", ByteArray(131_077) { (it % 251).toByte() }) }
        val directory = Files.createTempDirectory("lumina-history-save").toString().toPath()
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<ReceivedFileExportOutcome>()
        val calls = AtomicInteger()
        val history = history(backgroundScope, receipts) { source, available ->
            val lease = stageReceivedFileForExport(source, available, directory).getOrThrow()
            try {
                assertContentEquals(receipts.original("a"), FileSystem.SYSTEM.read(lease.path) { readByteArray() })
                calls.incrementAndGet()
                entered.complete(Unit)
                Result.success(finish.await())
            } finally {
                retireReceivedExport(lease)
            }
        }
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect(messages::add) }
        history.recordCompleted("a", "A", listOf(completed("a")), { true })
        val save = history.save("a")
        entered.await()
        assertEquals(setOf("a"), history.exportingTokens.value)
        history.save("a").join()
        assertEquals(1, calls.get(), "Duplicate Save cannot start another native picker/copy")
        assertTrue(messages.isEmpty(), "Full copy is not yet a confirmed Save")
        finish.complete(ReceivedFileExportOutcome.Saved)
        save.join()
        assertEquals(listOf(uiText(Res.string.pio_file_saved)), messages)
        assertTrue(history.exportingTokens.value.isEmpty())
        assertEquals(2, receipts.closed.get(), "Admission and staging each close their distinct reader exactly once")
        assertTrue(FileSystem.SYSTEM.list(directory).isEmpty(), "Completed export snapshots are retired")
        assertContentEquals(ByteArray(131_077) { (it % 251).toByte() }, receipts.original("a"))
        FileSystem.SYSTEM.delete(directory)
    }

    @Test fun saveCancellationKeepsReceiptAndDismissalCancelsOnlyItsExactTask() = runTest {
        val receipts = Receipts().apply { repeat(3) { add("token-$it", "file-$it", byteArrayOf(it.toByte())) } }
        val directory = Files.createTempDirectory("lumina-history-cancel").toString().toPath()
        val started = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val finish = ConcurrentHashMap<String, CompletableDeferred<ReceivedFileExportOutcome>>()
        repeat(3) {
            started["file-$it"] = CompletableDeferred()
            finish["file-$it"] = CompletableDeferred()
        }
        val history = history(backgroundScope, receipts) { source, available ->
            val lease = stageReceivedFileForExport(source, available, directory).getOrThrow()
            try {
                started.getValue(source.name).complete(Unit)
                Result.success(finish.getValue(source.name).await())
            } finally {
                retireReceivedExport(lease)
            }
        }
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect(messages::add) }
        history.recordCompleted("a", "A", (0..2).map { completed("token-$it") }, { true })
        val first = history.save("token-0")
        started.getValue("file-0").await()
        history.cancelSave("token-0").join()
        first.join()
        assertTrue(history.entries.value.any { it.token == "token-0" })
        assertTrue(receipts.forgotten.isEmpty())
        val restart = history.save("token-0")
        val second = history.save("token-1")
        started.getValue("file-1").await()
        runCurrent()
        history.save("token-2").join()
        assertEquals(setOf("token-0", "token-1"), history.exportingTokens.value, "At most two Save jobs including parked native handoff")
        history.dismiss("token-0").join()
        restart.join()
        assertFalse(second.isCompleted, "Dismiss does not cancel another receipt’s Save")
        assertEquals(listOf("token-0"), receipts.forgotten.toList())
        finish.getValue("file-1").complete(ReceivedFileExportOutcome.Cancelled)
        second.join()
        assertTrue(messages.none { it == uiText(Res.string.pio_file_saved) })
        assertTrue(FileSystem.SYSTEM.list(directory).isEmpty())
        assertContentEquals(byteArrayOf(0), receipts.original("token-0"))
        FileSystem.SYSTEM.delete(directory)
    }

    @Test fun receiptGoneBeforeSaveRemovesStaleMetadataAndUnsupportedPlatformDoesNotOpen() = runTest {
        val receipts = Receipts().apply { add("a", "a.txt", byteArrayOf(1)) }
        val history = history(backgroundScope, receipts)
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect(messages::add) }
        history.recordCompleted("a", "A", listOf(completed("a")), { true })
        receipts.forget("a")
        history.save("a").join()
        assertTrue(history.entries.value.isEmpty())
        assertEquals(listOf(uiText(Res.string.pio_received_file_no_longer_available)), messages)
        val unsupported =
            ReceivedFilesHistory(backgroundScope, receipts::open, receipts::forget, { _, _ ->
                error("Unsupported export must not run")
            }, saveSupported = false)
        receipts.add("b", "b.txt", byteArrayOf(2))
        unsupported.recordCompleted("b", "B", listOf(completed("b")), { true })
        val before = receipts.opened.size
        unsupported.save("b").join()
        assertEquals(before, receipts.opened.size)
        assertTrue(unsupported.exportingTokens.value.isEmpty())
    }

    @Test fun appCloseDrainsOwnedSaveAndSuppressesLateConfirmedOutcome() = runTest {
        val receipts = Receipts().apply { add("a", "a.txt", byteArrayOf(1)) }
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val history = history(backgroundScope, receipts) { source, available ->
            try {
                source.validate()
                assertTrue(available())
                entered.complete(Unit)
                withContext(NonCancellable) { finish.await() }
                Result.success(ReceivedFileExportOutcome.Saved)
            } finally {
                source.close()
            }
        }
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect(messages::add) }
        history.recordCompleted("a", "A", listOf(completed("a")), { true })
        val save = history.save("a")
        entered.await()
        val cleanup = history.close()
        assertFalse(cleanup.isCompleted, "Shutdown cannot finish before the exporter releases its acquired reader")
        finish.complete(Unit)
        save.join()
        cleanup.join()
        assertTrue(history.entries.value.isEmpty())
        assertTrue(history.exportingTokens.value.isEmpty())
        assertTrue(messages.isEmpty())
        assertEquals(2, receipts.closed.get(), "Exporter consumes its reader, controller must not close it twice")
        assertEquals(listOf("a"), receipts.forgotten.toList())
        assertContentEquals(byteArrayOf(1), receipts.original("a"))
    }

    @Test fun cancelledAppParentStillDrainsReadersAndRetiresKnownTokens() = runTest {
        val receipts = Receipts().apply { add("a", "a.txt", byteArrayOf(1)) }
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val history = history(appScope, receipts) { source, _ ->
            try {
                entered.complete(Unit)
                withContext(NonCancellable) { finish.await() }
                Result.success(ReceivedFileExportOutcome.Saved)
            } finally {
                source.close()
            }
        }
        try {
            history.recordCompleted("a", "A", listOf(completed("a")), { true })
            val save = history.save("a")
            entered.await()
            appScope.cancel()
            val cleanup = history.close()
            assertFalse(cleanup.isCompleted)
            finish.complete(Unit)
            save.join()
            cleanup.join()
            assertTrue(history.entries.value.isEmpty())
            assertEquals(listOf("a"), receipts.forgotten.toList())
            assertEquals(2, receipts.closed.get())
            assertContentEquals(byteArrayOf(1), receipts.original("a"))
        } finally {
            finish.complete(Unit)
            appScope.cancel()
            history.close().join()
        }
    }

    @Test fun localForgetFailureKeepsRowForExplicitRetryAndUnknownDismissIsIgnored() = runTest {
        val receipts = Receipts().apply { add("a", "a.txt", byteArrayOf(1)) }
        val calls = AtomicInteger()
        var fail = true
        val history = ReceivedFilesHistory(backgroundScope, receipts::open, forget = { token ->
            calls.incrementAndGet()
            if (fail) Result.failure(IllegalStateException("Injected local bridge unavailable")) else receipts.forget(token)
        }, export = { _, _ -> error("Not used") })
        val messages = mutableListOf<UiText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect(messages::add) }
        history.recordCompleted("a", "A", listOf(completed("a")), { true })
        history.dismiss("unknown").join()
        assertEquals(0, calls.get())
        history.dismiss("a").join()
        assertEquals(3, calls.get(), "Local retirement retries are bounded")
        assertEquals(listOf("a"), history.entries.value.map { it.token }, "Failed revocation remains available for explicit retry")
        assertEquals(listOf(uiText(Res.string.pio_couldn_t_remove_received_file)), messages)
        fail = false
        history.dismiss("a").join()
        assertEquals(4, calls.get())
        assertTrue(history.entries.value.isEmpty())
        assertEquals(listOf("a"), receipts.forgotten.toList())
        assertContentEquals(byteArrayOf(1), receipts.original("a"))
    }

    @Test fun unavailableReopenKeepsExactReceiptAndRetriesActualSnapshotBytes() = runTest {
        // Generic Swift type domains cannot identify which generated enum case
        // failed. Persistence also remains retryable after an unconfirmed write.
        for (code in listOf("InvalidInput", "LuminaFfiError", "lumina_ffi.LuminaFfiError", "Timeout", "Persistence")) {
            val bytes = ByteArray(131_077) { (it % 251).toByte() }
            val receipts = Receipts().apply { add("a", "retry.txt", bytes) }
            val directory = Files.createTempDirectory("lumina-history-reopen-retry").toString().toPath()
            var reopenFailure: FfiException? = null
            val exports = AtomicInteger()
            var copied: ByteArray? = null
            val history = ReceivedFilesHistory(backgroundScope, open = { token ->
                reopenFailure?.let { Result.failure(it) } ?: receipts.open(token)
            }, forget = receipts::forget, export = { source, available ->
                val lease = stageReceivedFileForExport(source, available, directory).getOrThrow()
                try {
                    copied = FileSystem.SYSTEM.read(lease.path) { readByteArray() }
                    exports.incrementAndGet()
                    Result.success(ReceivedFileExportOutcome.Saved)
                } finally {
                    retireReceivedExport(lease)
                }
            })
            val messages = mutableListOf<UiText>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect(messages::add) }
            try {
                history.recordCompleted("host", "Computer", listOf(completed("a")), { true })
                val admitted = history.entries.value.single()
                reopenFailure = FfiException("Retained receipt temporarily unavailable", code = code)
                history.save("a").join()
                assertEquals(
                    listOf(admitted.copy(receiptUnavailable = true)),
                    history.entries.value,
                    "Unavailable $code must preserve receipt identity and metadata while allowing retry",
                )
                assertTrue(receipts.forgotten.isEmpty(), "Unavailable $code cannot trigger Forget")
                assertEquals(0, exports.get(), "A failed reopen cannot authorize an export")
                assertTrue(history.exportingTokens.value.isEmpty())
                assertEquals(listOf(uiText(Res.string.pio_couldn_t_save_this_file_try_again)), messages)
                reopenFailure = null
                // Restore access to this same receipt; no second add/completion
                // token and no replacement transfer can make the retry pass.
                history.save("a").join()
                assertEquals(1, exports.get())
                assertContentEquals(bytes, copied ?: error("Retry did not stage actual bytes"))
                assertEquals(listOf(uiText(Res.string.pio_couldn_t_save_this_file_try_again), uiText(Res.string.pio_file_saved)), messages)
                assertEquals(listOf(admitted), history.entries.value)
                assertEquals(listOf("a", "a"), receipts.opened.toList(), "Admission and retry open the same capability")
                assertTrue(receipts.forgotten.isEmpty())
                assertEquals(2, receipts.closed.get(), "Admission and actual snapshot staging each close their reader once")
                assertTrue(FileSystem.SYSTEM.list(directory).isEmpty(), "Completed retry snapshot is actually retired")
                assertContentEquals(bytes, receipts.original("a"))
            } finally {
                reopenFailure = null
                history.close().join()
                collector.cancel()
                FileSystem.SYSTEM.delete(directory)
            }
        }
    }

    @Test fun ambiguousOrPersistenceForgetFailureKeepsRowForExactRetry() = runTest {
        for (code in listOf("LuminaFfiError", "lumina_ffi.LuminaFfiError", "InvalidInput", "Timeout", "Persistence")) {
            val receipts = Receipts().apply { add("a", "retry.txt", byteArrayOf(1, 2, 3)) }
            var failure: FfiException? = null
            val calls = AtomicInteger()
            val history = ReceivedFilesHistory(backgroundScope, receipts::open, forget = { token ->
                calls.incrementAndGet()
                failure?.let { Result.failure(it) } ?: receipts.forget(token)
            }, export = { _, _ -> error("Not used") })
            val messages = mutableListOf<UiText>()
            val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { history.messages.collect(messages::add) }
            var held: ReceivedFileSource? = null
            try {
                history.recordCompleted("host", "Computer", listOf(completed("a")), { true })
                val admitted = history.entries.value.single()
                val heldReader = receipts.open("a").getOrThrow()
                held = heldReader
                failure = FfiException("Retirement could not be confirmed", code = code)
                history.dismiss("a").join()
                assertEquals(3, calls.get(), "Failed retirement retains its normal bounded retry budget")
                assertEquals(listOf(admitted), history.entries.value, "$code is not proof of absence")
                assertTrue(receipts.forgotten.isEmpty())
                heldReader.validate()
                assertEquals(listOf(uiText(Res.string.pio_couldn_t_remove_received_file)), messages)
                failure = null
                history.dismiss("a").join()
                assertEquals(4, calls.get())
                assertTrue(history.entries.value.isEmpty())
                assertEquals(listOf("a"), receipts.forgotten.toList())
                assertFailsWith<IllegalStateException> { heldReader.validate() }
                assertContentEquals(byteArrayOf(1, 2, 3), receipts.original("a"))
            } finally {
                failure = null
                history.close().join()
                held?.close()
                collector.cancel()
            }
        }
    }

    @Test fun exactAbsentForgetRetiresOnlyItsGoneRowWithoutRetry() = runTest {
        val receipts = Receipts().apply {
            add("a", "gone.txt", byteArrayOf(1))
            add("b", "still-here.txt", byteArrayOf(2))
        }
        val calls = AtomicInteger()
        var alreadyGone = false
        val history = ReceivedFilesHistory(backgroundScope, receipts::open, forget = { token ->
            calls.incrementAndGet()
            if (token == "a" && alreadyGone) {
                Result.failure(FfiException("Authentic receipt already forgotten", code = "FileTransfer"))
            } else {
                receipts.forget(token)
            }
        }, export = { _, _ -> error("Not used") })
        try {
            history.recordCompleted("host", "Computer", listOf(completed("a"), completed("b")), { true })
            receipts.forget("a")
            alreadyGone = true
            history.dismiss("a").join()
            assertEquals(1, calls.get(), "Exact native absence needs no retry")
            assertEquals(listOf("b"), history.entries.value.map { it.token })
            val live = receipts.open("b").getOrThrow()
            try {
                live.validate()
                assertContentEquals(byteArrayOf(2), live.readChunk(65_536))
            } finally {
                live.close()
            }
            assertEquals(listOf("a"), receipts.forgotten.toList())
            assertContentEquals(byteArrayOf(1), receipts.original("a"))
        } finally {
            history.close().join()
        }
    }

    private fun history(
        scope: CoroutineScope,
        receipts: Receipts,
        export: suspend (ReceivedFileSource, () -> Boolean) -> Result<ReceivedFileExportOutcome> = { _, _ -> error("Not used") },
    ) = ReceivedFilesHistory(scope, receipts::open, receipts::forget, export)

    private fun completed(token: String) = FileTransferProgress(
        transferId = "same-wire-id",
        bytesTransferred = 999,
        totalBytes = 999,
        state = FileTransferState.Completed,
        fileName = "wire-name-must-not-authorize",
        direction = TransferDirection.DOWNLOAD,
        receivedFileToken = token,
    )

    private class Receipts {
        private class Receipt(val name: String, val bytes: ByteArray) {
            @Volatile var valid = true
        }
        private val originals = ConcurrentHashMap<String, Receipt>()
        val opened = ConcurrentLinkedQueue<String>()
        val forgotten = ConcurrentLinkedQueue<String>()
        val closed = AtomicInteger()

        @Volatile var onValidate: (() -> Unit)? = null
        fun add(token: String, name: String, bytes: ByteArray) {
            originals[token] = Receipt(name, bytes.copyOf())
        }
        fun original(token: String) = originals.getValue(token).bytes.copyOf()
        suspend fun open(token: String): Result<ReceivedFileSource> {
            opened.add(token)
            val receipt =
                originals[token]?.takeIf { it.valid } ?: return Result.failure(FfiException("Unknown receipt", code = "FileTransfer"))
            return Result.success(object : ReceivedFileSource {
                override val name = receipt.name
                override val size = receipt.bytes.size.toLong()
                private var offset = 0
                private var active = true
                override fun validate() {
                    onValidate?.invoke()
                    check(active && receipt.valid)
                }
                override fun readChunk(maxBytes: Int): ByteArray {
                    validate()
                    require(maxBytes in 1..65_536)
                    val end = (offset + maxBytes).coerceAtMost(receipt.bytes.size)
                    return receipt.bytes.copyOfRange(offset, end).also { offset = end }
                }
                override fun close() {
                    closed.incrementAndGet()
                    check(active) { "Reader closed twice" }
                    active = false
                }
            })
        }
        suspend fun forget(token: String): Result<Unit> {
            forgotten.add(token)
            originals[token]?.valid = false
            return Result.success(Unit)
        }
    }
}
