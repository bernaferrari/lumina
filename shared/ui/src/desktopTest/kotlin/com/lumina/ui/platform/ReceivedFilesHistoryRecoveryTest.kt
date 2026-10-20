package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedCatalogFile
import com.lumina.engine.files.ReceivedCatalogRecovery
import com.lumina.engine.files.ReceivedFileSource
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.rust.FfiException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Real history owner/Save/close ordering. Injected metadata is not a native disk authority proof. */
@OptIn(ExperimentalCoroutinesApi::class)
class ReceivedFilesHistoryRecoveryTest {
    @Test
    fun offlineRecoveredMetadataOpensOnlyExplicitSaveAndCurrentHostUpgradeCannotReopenIt() = runTest {
        val receipts = Receipts().apply { add("fresh-token", "catalog-name.txt", byteArrayOf(3, 1, 4)) }
        val recovery = MutableStateFlow(recovered("fresh-token"))
        var shutdowns = 0
        val history = ReceivedFilesHistory(
            backgroundScope,
            receipts::open,
            receipts::forget,
            export = { source, available ->
                try {
                    assertTrue(available())
                    source.validate()
                    assertEquals("catalog-name.txt", source.name)
                    assertContentEquals(byteArrayOf(3, 1, 4), source.readChunk(65_536))
                    assertTrue(source.readChunk(65_536).isEmpty())
                    Result.success(ReceivedFileExportOutcome.Saved)
                } finally {
                    source.close()
                }
            },
            durableOrdinaryFiles = true,
            catalogRecovery = recovery,
            shutdownCatalog = {
                shutdowns++
                Result.success(Unit)
            },
        )
        try {
            runCurrent()
            assertEquals(listOf("fresh-token"), history.entries.value.map { it.token })
            // The computer is unknown until a receipt names it; the dialog shows its own word for that.
            assertEquals("", history.entries.value.single().hostName)
            assertTrue(receipts.opened.isEmpty(), "Catalog metadata must not read or hash data in the history collector")
            history.recordCompleted("omarchy", "Omarchy", listOf(completed("fresh-token")), { true })
            assertEquals("Omarchy", history.entries.value.single().hostName)
            assertEquals("catalog-name.txt", history.entries.value.single().fileName)
            assertTrue(receipts.opened.isEmpty(), "A current wire callback cannot reopen an app-owned recovered row")
            history.save("fresh-token").join()
            assertEquals(listOf("fresh-token"), receipts.opened.toList())
            assertEquals(1, receipts.closed.get())
        } finally {
            history.close().join()
        }
        assertEquals(1, shutdowns)
        assertTrue(receipts.forgotten.isEmpty(), "Process shutdown must not be user Forget")
        assertContentEquals(byteArrayOf(3, 1, 4), receipts.original("fresh-token"))
    }

    @Test
    fun closeJoinsHeldOwnedExportBeforeCatalogShutdownAndRejectsLateMetadata() = runTest {
        val receipts = Receipts().apply { add("fresh-token", "a.txt", byteArrayOf(8)) }
        val recovery = MutableStateFlow(recovered("fresh-token"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val events = ConcurrentLinkedQueue<String>()
        val history = ReceivedFilesHistory(
            backgroundScope,
            receipts::open,
            receipts::forget,
            export = { source, _ ->
                withContext(NonCancellable) {
                    try {
                        entered.complete(Unit)
                        release.await()
                        Result.success(ReceivedFileExportOutcome.Cancelled)
                    } finally {
                        source.close()
                        events.add("reader-closed")
                    }
                }
            },
            durableOrdinaryFiles = true,
            catalogRecovery = recovery,
            shutdownCatalog = {
                assertEquals(0, receipts.activeReaders.get(), "Owned Save readers close before the catalog is shut down")
                events.add("catalog-shutdown")
                Result.success(Unit)
            },
        )
        val save = history.save("fresh-token")
        entered.await()
        val close = history.close()
        try {
            runCurrent()
            assertFalse(close.isCompleted, "Requesting cancellation is not joining the actual exporter")
            assertTrue(events.isEmpty())
            recovery.value = recovered("late-token")
        } finally {
            release.complete(Unit)
            save.join()
            close.join()
        }
        assertFalse(close.isCancelled, "The real close job must finish successfully")
        assertEquals(listOf("reader-closed", "catalog-shutdown"), events.toList())
        assertTrue(history.entries.value.isEmpty(), "A retired app owner cannot accept late catalog metadata")
        assertTrue(receipts.forgotten.isEmpty())
        assertContentEquals(byteArrayOf(8), receipts.original("fresh-token"))
    }

    @Test
    fun fullDurableHistoryCannotEvictOrdinaryReceiptsAndConfirmedForgetSurvivesRetryWakeFailure() = runTest {
        val receipts = Receipts().apply {
            repeat(65) { add("token-$it", "file-$it", byteArrayOf(it.toByte())) }
        }
        val recovery = MutableStateFlow(
            ReceivedCatalogRecovery(
                loading = false,
                files = (0..63).map { ReceivedCatalogFile("token-$it", "id-$it", "file-$it", 1) },
            ),
        )
        val history = ReceivedFilesHistory(
            backgroundScope,
            receipts::open,
            receipts::forget,
            export = { _, _ -> error("Not used") },
            durableOrdinaryFiles = true,
            catalogRecovery = recovery,
            retryCatalog = { throw IllegalStateException("Worker wake failed") },
        )
        try {
            runCurrent()
            history.recordCompleted("host", "Host", listOf(completed("token-64")), { true })
            assertEquals((0..63).map { "token-$it" }, history.entries.value.map { it.token })
            assertTrue(receipts.forgotten.isEmpty(), "Shared history pressure cannot revoke a durable native receipt")
            assertEquals(listOf("token-64"), receipts.opened.toList())
            val removed = history.dismiss("token-0")
            removed.join()
            assertFalse(removed.isCancelled, "A best-effort publication wake cannot turn confirmed Forget into failure")
            assertEquals(listOf("token-0"), receipts.forgotten.toList())
            assertEquals((1..63).map { "token-$it" }, history.entries.value.map { it.token })
            assertContentEquals(byteArrayOf(0), receipts.original("token-0"))
        } finally {
            history.close().join()
        }
        assertEquals(listOf("token-0"), receipts.forgotten.toList(), "Shutdown adds no durable Forget")
    }

    @Test
    fun failedBootstrapRemainsTruthfulAndExplicitRecoveryAdmitsFreshMetadataWithoutReadingData() = runTest {
        val receipts = Receipts()
        val recovery = MutableStateFlow(
            ReceivedCatalogRecovery(
                loading = false,
                error = "Couldn’t load the list of received files. The files themselves are safe in the received folder.",
            ),
        )
        var recoveries = 0
        val history = ReceivedFilesHistory(
            backgroundScope,
            receipts::open,
            receipts::forget,
            export = { _, _ -> error("Not used") },
            durableOrdinaryFiles = true,
            catalogRecovery = recovery,
            recoverCatalog = {
                recoveries++
                if (recoveries > 1) {
                    recovery.value = recovered("fresh-process-token")
                    Result.success(Unit)
                } else {
                    Result.failure(IllegalStateException("Catalog denied"))
                }
            },
        )
        try {
            runCurrent()
            assertEquals(1, recoveries)
            assertTrue(history.entries.value.isEmpty())
            assertTrue(history.recovery.value.error != null)
            assertTrue(receipts.opened.isEmpty())
            history.recoverReceivedFiles().join()
            runCurrent()
            assertEquals(2, recoveries)
            assertEquals(listOf("fresh-process-token"), history.entries.value.map { it.token })
            assertEquals(null, history.recovery.value.error)
            assertTrue(receipts.opened.isEmpty(), "Recovery publishes metadata without opening a path or token")
        } finally {
            history.close().join()
        }
    }

    @Test
    fun capturedCatalogSnapshotWaitingBehindAdmissionCannotRemoveNewRowOrCancelItsCurrentSave() = runTest {
        val receipts = Receipts().apply {
            add("old-token", "old.txt", byteArrayOf(1))
            add("current-token", "current.txt", byteArrayOf(2))
        }
        val recovery = MutableStateFlow(recovered("old-token"))
        val admissionEntered = CompletableDeferred<Unit>()
        val releaseAdmission = CompletableDeferred<Unit>()
        val saveEntered = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val historyScope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val history = ReceivedFilesHistory(
            historyScope,
            open = { token ->
                val opened = receipts.open(token)
                if (token == "current-token" && !admissionEntered.isCompleted) {
                    admissionEntered.complete(Unit)
                    releaseAdmission.await()
                }
                opened
            },
            forget = receipts::forget,
            export = { source, _ ->
                withContext(NonCancellable) {
                    try {
                        saveEntered.complete(Unit)
                        releaseSave.await()
                        Result.success(ReceivedFileExportOutcome.Cancelled)
                    } finally {
                        source.close()
                    }
                }
            },
            durableOrdinaryFiles = true,
            catalogRecovery = recovery,
        )
        val observations = ConcurrentLinkedQueue<List<String>>()
        val save = CompletableDeferred<Job>()
        val observer = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            history.entries.collect { rows ->
                val tokens = rows.map { it.token }
                observations += tokens
                if ("current-token" in tokens && !save.isCompleted) save.complete(history.save("current-token"))
            }
        }
        val record = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            history.recordCompleted("host", "Host", listOf(completed("current-token")), { true })
        }
        var firstAdmission = -1
        var rowsStayedPresent = false
        var saveStayedActive = false
        var saveEnteredWithinBound = false
        var finalTokens = emptyList<String>()
        var nothingForgotten = false
        try {
            admissionEntered.await()
            // The real collector captures this older pending snapshot and suspends on
            // history's actual admission mutex while the descriptor open is held.
            recovery.value = recovery.value.copy(pendingCount = 1)
            runCurrent()
            recovery.value = ReceivedCatalogRecovery(
                loading = false,
                files = listOf(
                    ReceivedCatalogFile("old-token", "catalog-id", "old.txt", 1),
                    ReceivedCatalogFile("current-token", "current-id", "current.txt", 1),
                ),
            )
            releaseAdmission.complete(Unit)
            record.join()
            // Admission returns from real IO. A virtual timeout can run ahead of
            // its continuation; keep this unchanged bound on a real-time dispatcher.
            saveEnteredWithinBound = withContext(Dispatchers.Default) {
                withTimeoutOrNull(3_000) {
                    saveEntered.await()
                    save.await()
                    true
                }
            } == true
            runCurrent()
            val observed = observations.toList()
            firstAdmission = observed.indexOfFirst { "current-token" in it }
            rowsStayedPresent = observed.drop(firstAdmission.coerceAtLeast(0)).all { "current-token" in it }
            saveStayedActive = save.isCompleted && save.getCompleted().isActive
            finalTokens = history.entries.value.map { it.token }
            nothingForgotten = receipts.forgotten.isEmpty()
        } finally {
            releaseAdmission.complete(Unit)
            releaseSave.complete(Unit)
            record.join()
            if (save.isCompleted) save.getCompleted().join()
            observer.cancel()
            observer.join()
            history.close().join()
        }
        assertTrue(firstAdmission >= 0)
        assertTrue(rowsStayedPresent, "A stale captured snapshot cannot erase the current row even briefly: $observations")
        assertTrue(saveEnteredWithinBound, "The actual owned Save must enter within its unchanged 3s bound")
        assertTrue(saveStayedActive, "An older catalog observation cannot cancel the current owned Save")
        assertEquals(listOf("old-token", "current-token"), finalTokens)
        assertTrue(nothingForgotten)
        assertEquals(0, receipts.activeReaders.get(), "Actual admission and Save readers close before assertions")
        assertContentEquals(byteArrayOf(2), receipts.original("current-token"))
    }

    private fun recovered(token: String) = ReceivedCatalogRecovery(
        loading = false,
        files = listOf(ReceivedCatalogFile(token, "catalog-id", "catalog-name.txt", 3)),
    )

    private fun completed(token: String) = FileTransferProgress(
        transferId = "wire-id",
        bytesTransferred = 999,
        totalBytes = 999,
        state = FileTransferState.Completed,
        fileName = "wire-name",
        direction = TransferDirection.DOWNLOAD,
        receivedFileToken = token,
    )

    private class Receipts {
        private class Receipt(val name: String, val bytes: ByteArray, var present: Boolean = true)
        private val originals = ConcurrentHashMap<String, Receipt>()
        val opened = ConcurrentLinkedQueue<String>()
        val forgotten = ConcurrentLinkedQueue<String>()
        val activeReaders = AtomicInteger()
        val closed = AtomicInteger()

        fun add(token: String, name: String, bytes: ByteArray) {
            originals[token] = Receipt(name, bytes.copyOf())
        }
        fun original(token: String): ByteArray = originals.getValue(token).bytes.copyOf()
        suspend fun open(token: String): Result<ReceivedFileSource> {
            opened.add(token)
            val receipt = originals[token]?.takeIf { it.present }
                ?: return Result.failure(FfiException("Unknown receipt", code = "FileTransfer"))
            activeReaders.incrementAndGet()
            return Result.success(object : ReceivedFileSource {
                override val name = receipt.name
                override val size = receipt.bytes.size.toLong()
                private var offset = 0
                private var active = true
                override fun validate() = check(active && receipt.present)
                override fun readChunk(maxBytes: Int): ByteArray {
                    validate()
                    require(maxBytes in 1..65_536)
                    val end = (offset + maxBytes).coerceAtMost(receipt.bytes.size)
                    return receipt.bytes.copyOfRange(offset, end).also { offset = end }
                }
                override fun close() {
                    check(active)
                    active = false
                    activeReaders.decrementAndGet()
                    closed.incrementAndGet()
                }
            })
        }
        suspend fun forget(token: String): Result<Unit> {
            forgotten.add(token)
            originals.getValue(token).present = false
            return Result.success(Unit)
        }
    }
}
