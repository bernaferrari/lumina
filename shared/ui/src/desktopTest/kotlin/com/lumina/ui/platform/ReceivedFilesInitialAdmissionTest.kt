package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedFileSource
import com.lumina.engine.files.ReceivedFolderSave
import com.lumina.engine.files.ReceivedFolderSource
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.protocol.TransferItemKind
import com.lumina.engine.rust.FfiException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Controlled common open/validate boundary with actual disk readers/staging and joined history.
 * Genuine native EOF/retained-parent controls remain separate. No native or OS-picker claim.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReceivedFilesInitialAdmissionTest {
    @Test fun nonabsenceOpenFailureHasOneVisibleExplicitRetryWithoutTerminalReplayIO() = runTest {
        val fixture = DiskReceipt()
        val exports = Files.createDirectory(fixture.root.resolve("exports")).toString().toPath()
        var copied: ByteArray? = null
        fixture.openFails.set(true)
        val history =
            ReceivedFilesHistory(backgroundScope, { token ->
                fixture.open(token)
            }, { token -> fixture.forget(token) }, export = { source, available ->
                val lease = stageReceivedFileForExport(source, available, exports).getOrThrow()
                try {
                    copied = FileSystem.SYSTEM.read(lease.path) { readByteArray() }
                    Result.success(ReceivedFileExportOutcome.Saved)
                } finally {
                    retireReceivedExport(lease)
                }
            })
        val first: Set<String>
        val initial: List<ReceivedFileHistoryEntry>
        val replays: List<Set<String>>
        val afterRetry: List<ReceivedFileHistoryEntry>
        val finalObserved: Set<String>
        val finalOpens: List<String>
        val finalCloses: Int
        val original: ByteArray
        val stagingEmpty: Boolean
        try {
            first = history.recordCompleted("host", "Computer", listOf(completed("a")), { true })
            initial = history.entries.value
            replays = (1..16).map { history.recordCompleted("host", "Computer", listOf(completed("a")), { true }) }
            fixture.openFails.set(false)
            history.save("a").join()
            afterRetry = history.entries.value
            finalObserved = history.recordCompleted("host", "Computer", listOf(completed("a")), { true })
            finalOpens = fixture.opened.toList()
            finalCloses = fixture.closed.get()
            original = Files.readAllBytes(fixture.original)
            stagingEmpty = FileSystem.SYSTEM.list(exports).isEmpty()
        } finally {
            fixture.openFails.set(false)
            history.close().join()
            fixture.close()
        }
        // All real readers, writes, staging and history owners have retired before causal assertions.
        assertEquals(listOf("a"), initial.map { it.token }, "A retained nonabsence failure needs a visible retry row")
        assertTrue(first.isEmpty(), "Failed validation cannot finalize observation")
        assertTrue(replays.all { it.isEmpty() })
        assertEquals(listOf("a", "a"), finalOpens, "Terminal replay must not reopen; explicit Save reopens this same token once")
        assertEquals(listOf("a"), afterRetry.map { it.token })
        assertEquals(listOf("original ü.txt"), afterRetry.map { it.fileName }, "Verified reader metadata replaces the retry label")
        assertEquals(listOf(fixture.bytes.size.toLong()), afterRetry.map { it.size })
        assertEquals(setOf("a"), finalObserved)
        assertContentEquals(fixture.bytes, copied ?: error("Explicit retry did not stage actual received bytes"))
        assertContentEquals(fixture.bytes, original)
        assertEquals(1, finalCloses, "Only the successful retry acquired a reader")
        assertTrue(stagingEmpty)
        assertEquals(listOf("a"), fixture.forgotten.toList(), "Shutdown revokes only the admitted exact receipt")
    }

    @Test fun initialValidationFailureClosesItsReaderThenExplicitRetryValidatesTheSameReceipt() = runTest {
        val fixture = DiskReceipt()
        val exports = Files.createDirectory(fixture.root.resolve("exports")).toString().toPath()
        var copied: ByteArray? = null
        fixture.validateFails.set(true)
        val history =
            ReceivedFilesHistory(backgroundScope, { token ->
                fixture.open(token)
            }, { token -> fixture.forget(token) }, export = { source, available ->
                val lease = stageReceivedFileForExport(source, available, exports).getOrThrow()
                try {
                    copied = FileSystem.SYSTEM.read(lease.path) { readByteArray() }
                    Result.success(ReceivedFileExportOutcome.Saved)
                } finally {
                    retireReceivedExport(lease)
                }
            })
        val observed: Set<String>
        val initial: List<ReceivedFileHistoryEntry>
        val closesAfterFailure: Int
        val afterRetry: List<ReceivedFileHistoryEntry>
        val finalOpens: List<String>
        val finalCloses: Int
        try {
            observed = history.recordCompleted("host", "Computer", listOf(completed("a")), { true })
            initial = history.entries.value
            closesAfterFailure = fixture.closed.get()
            repeat(16) { history.recordCompleted("host", "Computer", listOf(completed("a")), { true }) }
            fixture.validateFails.set(false)
            history.save("a").join()
            afterRetry = history.entries.value
            finalOpens = fixture.opened.toList()
            finalCloses = fixture.closed.get()
        } finally {
            fixture.validateFails.set(false)
            history.close().join()
            fixture.close()
        }
        assertEquals(listOf("a"), initial.map { it.token })
        assertTrue(observed.isEmpty())
        assertEquals(1, closesAfterFailure)
        assertEquals(listOf("a", "a"), finalOpens)
        assertEquals(2, finalCloses, "Both failed admission and successful actual staging close exactly once")
        assertEquals(listOf("original ü.txt"), afterRetry.map { it.fileName })
        assertContentEquals(fixture.bytes, copied ?: error("Retry did not stage actual bytes"))
        assertEquals(listOf("a"), fixture.forgotten.toList())
    }

    @Test fun exactAbsenceIsFinalAndCannotCreateAnUnavailableRowOrRevokeOtherData() = runTest {
        val fixture = DiskReceipt()
        val history =
            ReceivedFilesHistory(backgroundScope, { token ->
                fixture.open(token)
            }, { token -> fixture.forget(token) }, export = { _, _ -> error("No export") })
        val observed: Set<String>
        val rows: List<ReceivedFileHistoryEntry>
        try {
            observed = history.recordCompleted("host", "Computer", listOf(completed("missing")), { true })
            rows = history.entries.value
        } finally {
            history.close().join()
            fixture.close()
        }
        assertEquals(setOf("missing"), observed)
        assertTrue(rows.isEmpty())
        assertTrue(fixture.forgotten.isEmpty())
        assertEquals(0, fixture.closed.get())
    }

    @Test fun aRetiredOwnerCannotPublishAnUnavailableRowFromItsDelayedOpenResult() = runTest {
        val fixture = DiskReceipt()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var current = true
        val history = ReceivedFilesHistory(backgroundScope, open = { token ->
            fixture.opened += token
            entered.complete(Unit)
            release.await()
            Result.failure(FfiException("Retained receipt unavailable", "InvalidInput"))
        }, forget = { token -> fixture.forget(token) }, export = { _, _ -> error("No export") })
        var observed: Set<String>? = null
        val record = backgroundScope.launch {
            observed = history.recordCompleted("host", "Computer", listOf(completed("a")), { current })
        }
        val rows: List<ReceivedFileHistoryEntry>
        try {
            entered.await()
            current = false
            release.complete(Unit)
            record.join()
            rows = history.entries.value
        } finally {
            release.complete(Unit)
            record.join()
            history.close().join()
            fixture.close()
        }
        assertTrue(rows.isEmpty())
        assertTrue(observed.orEmpty().isEmpty(), "Retirement is neither successful admission nor exact absence")
        assertTrue(fixture.forgotten.isEmpty(), "Never-admitted unknown ownership cannot retire a receipt")
    }

    @Test fun unavailableFolderRetryUsesOnlyItsTypedNativeBoundaryAndExactReceipt() = runTest {
        val fixture = DiskReceipt()
        var unavailable = true
        var folderOpens = 0
        var folderCloses = 0
        var copied: ByteArray? = null
        var active = true
        val history = ReceivedFilesHistory(
            backgroundScope,
            open = { error("Folder token cannot open a file receipt") },
            forget = { error("Folder token cannot revoke a file receipt") },
            export = { _, _ -> error("Folder cannot enter the file exporter") },
            openFolder = { token ->
                check(token == "folder")
                folderOpens++
                if (unavailable) {
                    Result.failure(FfiException("Retained folder unavailable", "InvalidInput"))
                } else {
                    Result.success(object : ReceivedFolderSource {
                        private var closed = false
                        override val name = "verified folder"
                        override val size = fixture.bytes.size.toLong()
                        override fun validate() {
                            check(active && !closed)
                            check(Files.readAllBytes(fixture.original).contentEquals(fixture.bytes))
                        }
                        override fun saveTo(parentPath: String, folderName: String): ReceivedFolderSave =
                            error("Native publication is independently gated")
                        override fun close() {
                            check(!closed)
                            closed = true
                            folderCloses++
                        }
                    })
                }
            },
            forgetFolder = { token ->
                check(token == "folder")
                active = false
                Result.success(Unit)
            },
            exportFolder = { source, available ->
                try {
                    check(available())
                    source.validate()
                    copied = Files.readAllBytes(fixture.original)
                    Result.success(ReceivedFolderExportOutcome.Saved)
                } finally {
                    source.close()
                }
            },
            folderSaveSupported = true,
        )
        val first: Set<String>
        val initial: List<ReceivedFileHistoryEntry>
        val afterRetry: List<ReceivedFileHistoryEntry>
        try {
            first = history.recordCompleted("host", "Computer", listOf(completed("folder", folder = true)), { true })
            initial = history.entries.value
            repeat(16) { history.recordCompleted("host", "Computer", listOf(completed("folder", folder = true)), { true }) }
            unavailable = false
            history.save("folder").join()
            afterRetry = history.entries.value
        } finally {
            unavailable = false
            history.close().join()
            fixture.close()
        }
        assertTrue(first.isEmpty())
        assertEquals(listOf(TransferItemKind.Folder), initial.map { it.itemKind })
        assertEquals(listOf("folder"), afterRetry.map { it.token })
        assertEquals(listOf("verified folder"), afterRetry.map { it.fileName })
        assertEquals(2, folderOpens)
        assertEquals(1, folderCloses)
        assertContentEquals(fixture.bytes, copied ?: error("Typed explicit retry did not reach its actual read boundary"))
        assertTrue(!active)
    }

    @Test fun unavailableRowsUseTheExisting64ReceiptBoundAndRetireOnlyTheirTypedTokens() = runTest {
        val root = Files.createTempDirectory("lumina-unavailable-bound")
        val originals = (0..64).associate { index ->
            val token = "token-$index"
            token to Files.write(root.resolve(token), byteArrayOf(index.toByte()))
        }
        val active = originals.keys.toMutableSet()
        val opened = mutableListOf<String>()
        val forgotten = mutableListOf<String>()
        val history = ReceivedFilesHistory(backgroundScope, open = { token ->
            opened += token
            if (token in active) {
                Result.failure(FfiException("Retained receipt unavailable", "InvalidInput"))
            } else {
                Result.failure(FfiException("Absent", "FileTransfer"))
            }
        }, forget = { token ->
            check(token in originals)
            forgotten += token
            active.remove(token)
            Result.success(Unit)
        }, export = { _, _ -> error("No export") })
        val rows: List<ReceivedFileHistoryEntry>
        val observed: List<Set<String>>
        val opensAfterReplay: Int
        val retiredBeforeShutdown: List<String>
        val originalBytes: List<ByteArray>
        try {
            observed = originals.keys.map { history.recordCompleted("host", "Computer", listOf(completed(it)), { true }) }
            rows = history.entries.value
            repeat(16) { history.recordCompleted("host", "Computer", originals.keys.drop(1).map { completed(it) }, { true }) }
            opensAfterReplay = opened.size
            retiredBeforeShutdown = forgotten.toList()
            originalBytes = originals.values.map(Files::readAllBytes)
        } finally {
            history.close().join()
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
        assertTrue(observed.all { it.isEmpty() })
        assertEquals((1..64).map { "token-$it" }, rows.map { it.token })
        assertEquals(65, opensAfterReplay, "Existing unavailable rows do not reopen on every unrelated transfer snapshot")
        assertEquals(listOf("token-0"), retiredBeforeShutdown)
        assertEquals(65, forgotten.size)
        assertEquals(65, forgotten.toSet().size, "Eviction and shutdown revoke each app-owned token exactly once")
        originalBytes.forEachIndexed { index, bytes -> assertContentEquals(byteArrayOf(index.toByte()), bytes) }
    }

    private fun completed(token: String, folder: Boolean = false) = FileTransferProgress(
        transferId = "wire-$token", bytesTransferred = 999, totalBytes = 999,
        state = FileTransferState.Completed, fileName = "callback retry label",
        direction = TransferDirection.DOWNLOAD,
        receivedFileToken = token.takeUnless { folder },
        itemKind = if (folder) TransferItemKind.Folder else TransferItemKind.File,
        receivedFolderToken = token.takeIf { folder },
    )

    private class DiskReceipt {
        val root: Path = Files.createTempDirectory("lumina-initial-receipt")
        val original: Path = root.resolve("original ü.txt")
        val bytes = ByteArray(131_077) { (it % 251).toByte() }
        val opened = ConcurrentLinkedQueue<String>()
        val forgotten = ConcurrentLinkedQueue<String>()
        val closed = AtomicInteger()
        val openFails = AtomicBoolean(false)
        val validateFails = AtomicBoolean(false)
        private val valid = AtomicBoolean(true)
        init {
            Files.write(original, bytes)
        }
        fun open(token: String): Result<ReceivedFileSource> {
            opened += token
            if (token != "a" || !valid.get()) return Result.failure(FfiException("Unknown receipt", "FileTransfer"))
            if (openFails.get()) return Result.failure(FfiException("Retained receipt unavailable", "InvalidInput"))
            val identity = Files.readAttributes(original, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()
            val input = FileInputStream(original.toFile())
            return Result.success(object : ReceivedFileSource {
                private var retired = false
                override val name = original.fileName.toString()
                override val size = bytes.size.toLong()
                override fun validate() {
                    if (validateFails.get()) throw FfiException("Retained source validation failed", "InvalidInput")
                    check(!retired && valid.get())
                    val current = Files.readAttributes(original, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    check(current.isRegularFile && current.fileKey() == identity && current.size() == size)
                    check(input.channel.size() == size)
                }
                override fun readChunk(maxBytes: Int): ByteArray {
                    validate()
                    require(maxBytes in 1..65_536)
                    val buffer = ByteArray(maxBytes)
                    val count = input.read(buffer)
                    return if (count < 0) byteArrayOf() else buffer.copyOf(count)
                }
                override fun close() {
                    check(!retired)
                    retired = true
                    input.close()
                    closed.incrementAndGet()
                }
            })
        }
        fun forget(token: String): Result<Unit> {
            check(token == "a")
            forgotten += token
            valid.set(false)
            return Result.success(Unit)
        }
        fun close() {
            // Fixture files are our own originals/private staging; no foreign/provider path is touched.
            Files.walk(root).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
        }
    }
}
