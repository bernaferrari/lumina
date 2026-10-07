package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.claimStagedTransfer
import com.lumina.ui.platform.discardUnclaimedStagedTransfer
import com.lumina.ui.platform.purgeStaleFilesIn
import com.lumina.ui.platform.releaseStagedTransfer
import com.lumina.ui.platform.stageTransfer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Real private files plus actual admission, callback, cancellation, and retirement paths. */
class SessionFileStagingTest {
    private val fs = FileSystem.SYSTEM

    private class Engine : ProtocolEngine {
        val cancelled = mutableListOf<String>()
        override val transport = TransportType.QUIC
        override val isConnected = true
        override suspend fun connect(session: NegotiatedSession) = Result.success(Unit)
        override suspend fun disconnect() = Result.success(Unit)
        override fun observeVideoFrames() = emptyFlow<VideoFrame>()
        override fun observeMetrics() = emptyFlow<StreamMetrics>()
        override suspend fun sendInputEvent(event: InputEvent) = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload) = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest) = Result.success(FileTransferHandle("upload", 7))
        override suspend fun cancelFileTransfer(transferId: String): Result<Unit> {
            cancelled += transferId
            return Result.success(Unit)
        }
        override suspend fun startAudio() = Result.success(Unit)
        override suspend fun stopAudio() = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame) = Result.success(Unit)
    }

    private suspend fun stage(root: Path, name: String = "my photo.txt"): String =
        stageTransfer("upload", name, root) { fs.write(it) { writeUtf8("payload") } }.getOrThrow()

    private fun <T> privateFiles(block: (Path) -> T): T {
        val root = Files.createTempDirectory("lumina-staging-test-").toString().toPath()
        return try {
            block(root)
        } finally {
            fs.deleteRecursively(root)
        }
    }

    @Test fun preservesFilenameAndCleansOnlyItsMintedStage() = privateFiles { root ->
        runBlocking {
            val original = root / "original.txt"
            fs.write(original) { writeUtf8("original") }
            val first = stage(root)
            val second = stage(root)
            assertEquals("my photo.txt", first.toPath().name)
            assertNotEquals(first, second)
            discardUnclaimedStagedTransfer(first)
            assertFalse(fs.exists(first.toPath()))
            assertFalse(fs.exists(first.toPath().parent!!))
            assertEquals("original", fs.read(original) { readUtf8() })
            assertEquals("payload", fs.read(second.toPath()) { readUtf8() })
            discardUnclaimedStagedTransfer(original.toString())
            assertTrue(fs.exists(original))
            discardUnclaimedStagedTransfer(second)
        }
    }

    @Test fun fullByteProgressKeepsSourceUntilReceiverCompletion() = privateFiles { root ->
        runBlocking {
            val staging = SessionFileStaging()
            val engine = Engine()
            val path = stage(root)
            staging.send(engine, path) { Result.success(FileTransferHandle("one", 7)) }.getOrThrow()
            staging.onTransfers(engine, listOf(FileTransferProgress("one", 7, 7, FileTransferState.WaitingForReceiver)))
            assertTrue(fs.exists(path.toPath()))
            staging.onTransfers(engine, listOf(FileTransferProgress("one", 7, 7, FileTransferState.Completed)))
            assertFalse(fs.exists(path.toPath()))
        }
    }

    @Test fun completionBeforeAdmissionReturnsStillCleansStage() = privateFiles { root ->
        runBlocking {
            val staging = SessionFileStaging()
            val engine = Engine()
            val path = stage(root)
            staging.send(engine, path) {
                staging.onTransfers(engine, listOf(FileTransferProgress("early", 7, 7, FileTransferState.Completed)))
                Result.success(FileTransferHandle("early", 7))
            }.getOrThrow()
            assertFalse(fs.exists(path.toPath()))
        }
    }

    @Test fun retiringPendingAdmissionCancelsLateHandleAndPreservesOtherOwner() = privateFiles { root ->
        runBlocking {
            val staging = SessionFileStaging()
            val old = Engine()
            val current = Engine()
            val oldPath = stage(root)
            val currentPath = stage(root)
            val entered = CompletableDeferred<Unit>()
            val returned = CompletableDeferred<Unit>()
            val pending = async {
                staging.send(old, oldPath) {
                    entered.complete(Unit)
                    returned.await()
                    Result.success(FileTransferHandle("same-id", 7))
                }
            }
            entered.await()
            staging.send(current, currentPath) { Result.success(FileTransferHandle("same-id", 7)) }.getOrThrow()
            staging.retire(old)
            returned.complete(Unit)
            assertTrue(pending.await().isFailure)
            assertEquals(listOf("same-id"), old.cancelled)
            assertFalse(fs.exists(oldPath.toPath()))
            assertTrue(fs.exists(currentPath.toPath()))
            staging.onTransfers(old, listOf(FileTransferProgress("same-id", 7, 7, FileTransferState.Completed)))
            assertTrue(fs.exists(currentPath.toPath()))
            staging.retire(current)
        }
    }

    @Test fun deniedOrMissingSessionCleansStageAndNeverDeletesOriginal() = privateFiles { root ->
        runBlocking {
            val io = SessionRemoteIo()
            val denied = stage(root)
            val missing = stage(root)
            assertTrue(io.uploadFile(Engine(), denied, SessionPermissions(canFileTransfer = false)).isFailure)
            assertTrue(io.uploadFile(null, missing, SessionPermissions()).isFailure)
            assertFalse(fs.exists(denied.toPath()))
            assertFalse(fs.exists(missing.toPath()))
            val original = root / "original.txt"
            fs.write(original) { writeUtf8("keep") }
            assertTrue(io.uploadFile(null, original.toString(), SessionPermissions()).isFailure)
            assertEquals("keep", fs.read(original) { readUtf8() })
        }
    }

    @Test fun failedAndCancelledAdmissionCleanOwnedFiles() = privateFiles { root ->
        runBlocking {
            val staging = SessionFileStaging()
            val engine = Engine()
            val failed = stage(root)
            assertTrue(staging.send(engine, failed) { Result.failure(IllegalStateException("denied")) }.isFailure)
            assertFalse(fs.exists(failed.toPath()))
            val cancelled = stage(root)
            val entered = CompletableDeferred<Unit>()
            val pending = launch {
                staging.send(engine, cancelled) {
                    entered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                    Result.success(FileTransferHandle("unused", 7))
                }
            }
            entered.await()
            pending.cancel()
            pending.join()
            assertFalse(fs.exists(cancelled.toPath()))
        }
    }

    @Test fun cancellationWhileCopyingRemovesPartialAndTaskDirectory() = privateFiles { root ->
        runBlocking {
            val entered = CompletableDeferred<Path>()
            val pending = launch {
                stageTransfer("upload", "partial.txt", root) {
                    fs.write(it) { writeUtf8("partial") }
                    entered.complete(it)
                    CompletableDeferred<Unit>().await()
                }
            }
            val partial = entered.await()
            pending.cancel()
            pending.join()
            assertFalse(fs.exists(partial))
            assertFalse(fs.exists(partial.parent!!))
        }
    }

    @Test fun retirementRetriesBusyMintedSourceAfterDisconnect() = privateFiles { root ->
        runBlocking {
            var attempts = 0
            val staging = SessionFileStaging { lease ->
                attempts++
                if (attempts < 3) false else releaseStagedTransfer(lease)
            }
            val engine = Engine()
            val path = stage(root)
            staging.send(engine, path) { Result.success(FileTransferHandle("busy", 7)) }.getOrThrow()
            staging.retire(engine)
            assertTrue(fs.exists(path.toPath()), "A busy source retains its minted cleanup capability")
            staging.retire(engine, retryPendingDeletes = true)
            assertEquals(3, attempts)
            assertFalse(fs.exists(path.toPath()))
        }
    }

    @Test fun claimedFileCannotBeDiscardedOrClaimedTwice() = privateFiles { root ->
        runBlocking {
            val path = stage(root)
            val lease = assertNotNull(claimStagedTransfer(path))
            discardUnclaimedStagedTransfer(path)
            assertTrue(fs.exists(path.toPath()))
            assertTrue(runCatching { claimStagedTransfer(path) }.exceptionOrNull() is IllegalStateException)
            assertTrue(releaseStagedTransfer(lease))
            assertFalse(fs.exists(path.toPath()))
        }
    }

    @Test fun replacedTaskDirectoryCannotDeleteOutsideFile() = privateFiles { root ->
        runBlocking {
            val outside = root / "outside"
            fs.createDirectory(outside)
            val victim = outside / "my photo.txt"
            fs.write(victim) { writeUtf8("keep") }
            val path = stage(root)
            val lease = assertNotNull(claimStagedTransfer(path))
            fs.deleteRecursively(lease.directory)
            fs.createSymlink(lease.directory, outside)
            assertFalse(releaseStagedTransfer(lease))
            assertEquals("keep", fs.read(victim) { readUtf8() })
            fs.delete(lease.directory)
            assertTrue(releaseStagedTransfer(lease))
        }
    }

    @Test fun stalePurgePreservesUnknownContentsAndDoesNotFollowLinks() = privateFiles { root ->
        runBlocking {
            val path = stage(root)
            val extra = path.toPath().parent!! / "unowned.txt"
            fs.write(extra) { writeUtf8("keep") }
            val foreign = root / "foreign"
            fs.createDirectory(foreign)
            fs.write(foreign / ".lumina-transfer-owner") { writeUtf8("../escape") }
            fs.write(foreign / "untouched.txt") { writeUtf8("keep") }
            purgeStaleFilesIn(root, -1)
            assertFalse(fs.exists(path.toPath()))
            assertEquals("keep", fs.read(extra) { readUtf8() })
            assertEquals("keep", fs.read(foreign / "untouched.txt") { readUtf8() })
            discardUnclaimedStagedTransfer(path)
        }
    }

    @Test fun cancelledTerminalCleanupDoesNotRetainAnAlreadyReleasedCapability() = privateFiles { root ->
        runBlocking {
            withTimeout(5_000) {
                val released = CompletableDeferred<Unit>()
                val returnRelease = CompletableDeferred<Unit>()
                var releaseCalls = 0
                val staging = SessionFileStaging { lease ->
                    releaseCalls++
                    val removed = releaseStagedTransfer(lease)
                    if (removed) {
                        // Actual file and minted registry entry are already gone. Park only
                        // the result handoff before SessionFileStaging removes its owner record.
                        released.complete(Unit)
                        returnRelease.await()
                    }
                    removed
                }
                val engine = Engine()
                val path = stage(root)
                staging.send(engine, path) { Result.success(FileTransferHandle("released", 7)) }.getOrThrow()
                val cleanup = launch {
                    staging.onTransfers(engine, listOf(FileTransferProgress("released", 7, 7, FileTransferState.Completed)))
                }
                try {
                    released.await()
                    assertFalse(fs.exists(path.toPath()), "The real staged copy was removed before cancellation")
                    cleanup.cancel()
                    returnRelease.complete(Unit)
                    cleanup.join()
                    assertTrue(cleanup.isCancelled, "The actual cleanup caller was cancelled")
                    // Repeat actual owner retirement without reflecting private lists. A
                    // consumed capability must no longer be retried as a pending deletion.
                    staging.retire(engine)
                    staging.retire(engine)
                    assertEquals(1, releaseCalls, "Retirement retained an already released minted capability")
                    assertFalse(fs.exists(path.toPath()))
                } finally {
                    returnRelease.complete(Unit)
                    cleanup.cancel()
                    cleanup.join()
                }
            }
        }
    }

    @Test fun cancelledDiscardDoesNotStrandItsMintedStagedFile() = privateFiles { root ->
        runBlocking {
            withTimeout(5_000) {
                val path = stage(root)
                val discard = launch(start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().cancel()
                    // Exercise the real uncontended claim followed by its actual IO dispatch,
                    // without a production hook or any private registry reflection.
                    discardUnclaimedStagedTransfer(path)
                }
                try {
                    discard.join()
                    assertTrue(discard.isCancelled, "The actual discard caller entered cancellation")
                    val existedAfterCancellation = fs.exists(path.toPath())
                    discardUnclaimedStagedTransfer(path)
                    assertFalse(
                        fs.exists(path.toPath()),
                        "A claimed minted copy survived cancelled discard and public retry; existed after cancellation=$existedAfterCancellation",
                    )
                } finally {
                    discard.cancel()
                    discard.join()
                    // privateFiles removes only this test-owned scratch tree even if the
                    // original bug has made its minted capability inaccessible to public retry.
                }
            }
        }
    }
}
