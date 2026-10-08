package com.lumina.engine.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class FileTransferSnapshotsTest {
    @Test
    fun acceptedLocalFinishingSurvivesDisconnectAndReceivesActualCompletion() = runBlocking {
        val retainer = FileTransferSnapshots("native")
        val finishing = FileTransferProgress(
            "accepted-eof",
            4,
            4,
            state = FileTransferState.SavingReceivedFile,
            fileName = "source.txt",
            direction = TransferDirection.DOWNLOAD,
            canCancel = false,
        )
        retainer.publish(finishing)
        retainer.interruptActive()
        assertEquals(finishing, retainer.snapshots.first().single())
        val completed = finishing.copy(state = FileTransferState.Completed, receivedFileToken = "actual-native-receipt")
        retainer.publish(completed)
        assertEquals(completed, retainer.snapshots.first().single())
        retainer.interruptActive()
        assertEquals(completed, retainer.snapshots.first().single())
    }

    @Test
    fun replacementVncRetainerDoesNotReuseThePreviousTransferHandle() = replacementRetainer("vnc")

    @Test
    fun replacementRdpRetainerDoesNotReuseThePreviousTransferHandle() = replacementRetainer("rdp")

    private fun replacementRetainer(prefix: String) = runBlocking {
        withTimeout(2000) {
            val previous = FileTransferSnapshots(prefix)
            val completed = previous.blockingTransfer("original.bin", TransferDirection.UPLOAD) { 23L }.getOrThrow()
            val previousSnapshot = previous.snapshots.first().single()
            assertEquals(FileTransferState.Completed, previousSnapshot.state)
            assertEquals(completed.id, previousSnapshot.transferId)

            val replacement = FileTransferSnapshots(prefix)
            val finish = CompletableDeferred<Long>()
            val transfer = async(start = CoroutineStart.UNDISPATCHED) {
                replacement.blockingTransfer("replacement.bin", TransferDirection.DOWNLOAD) { finish.await() }
            }
            try {
                val pending = replacement.snapshots.first().single()
                assertEquals(FileTransferState.Pending, pending.state)
                assertNotEquals(completed.id, pending.transferId)
                assertEquals("replacement.bin", pending.fileName)
                previous.interruptActive()
                assertEquals(previousSnapshot, previous.snapshots.first().single())
                assertEquals(pending, replacement.snapshots.first().single())

                finish.complete(41L)
                val newHandle = transfer.await().getOrThrow()
                assertNotEquals(completed.id, newHandle.id)
                assertEquals(pending.transferId, newHandle.id)
                assertEquals(FileTransferState.Completed, replacement.snapshots.first().single().state)
            } finally {
                finish.complete(41L)
            }
        }
    }

    @Test
    fun interruptedBlockingTransferIgnoresStaleProgressButPublishesActualCompletion() = runBlocking {
        withTimeout(2000) {
            val retainer = FileTransferSnapshots("vnc")
            val finish = CompletableDeferred<Long>()
            val operation = async(start = CoroutineStart.UNDISPATCHED) {
                retainer.blockingTransfer("download.bin", TransferDirection.DOWNLOAD) { finish.await() }
            }
            try {
                val admitted = retainer.snapshots.first().single()
                retainer.interruptActive()
                val interrupted = retainer.snapshots.first().single()
                assertEquals(FileTransferState.Interrupted, interrupted.state)
                assertEquals(FileTransferFailure.Disconnected, interrupted.error)
                assertFalse(interrupted.canCancel)

                listOf(FileTransferState.Pending, FileTransferState.Transferring, FileTransferState.WaitingForReceiver).forEach {
                    retainer.publish(admitted.copy(state = it, bytesTransferred = 7, totalBytes = 19, canCancel = true))
                    assertEquals(interrupted, retainer.snapshots.first().single())
                }

                finish.complete(19L)
                val handle = operation.await().getOrThrow()
                val completed = retainer.snapshots.first().single()
                assertEquals(admitted.transferId, handle.id)
                assertEquals(FileTransferState.Completed, completed.state)
                assertEquals(19L, completed.bytesTransferred)
                assertEquals(19L, completed.totalBytes)
                assertEquals(null, completed.error)
                assertEquals("download.bin", completed.fileName)
                assertFalse(completed.canCancel)
            } finally {
                finish.complete(19L)
            }
        }
    }

    @Test
    fun interruptedBlockingTransferPublishesItsActualFailure() = runBlocking {
        withTimeout(2000) {
            val retainer = FileTransferSnapshots("rdp")
            val finish = CompletableDeferred<Unit>()
            val failure = IllegalStateException("Share became unavailable")
            val operation = async(start = CoroutineStart.UNDISPATCHED) {
                retainer.blockingTransfer("upload.bin", TransferDirection.UPLOAD) {
                    finish.await()
                    throw failure
                }
            }
            try {
                retainer.interruptActive()
                assertEquals(FileTransferState.Interrupted, retainer.snapshots.first().single().state)
                finish.complete(Unit)
                assertSame(failure, operation.await().exceptionOrNull())
                val failed = retainer.snapshots.first().single()
                assertEquals(FileTransferState.Failed, failed.state)
                assertEquals(FileTransferFailure.WriteFailed, failed.error)
            } finally {
                finish.complete(Unit)
            }
        }
    }

    @Test
    fun completedTransferNeverChangesAfterLateProgressFailureOrInterruption() = runBlocking {
        val retainer = FileTransferSnapshots("native")
        val handle = retainer.blockingTransfer("complete.bin", TransferDirection.UPLOAD) { 11L }.getOrThrow()
        val completed = retainer.snapshots.first().single()
        assertEquals(handle.id, completed.transferId)
        assertEquals(FileTransferState.Completed, completed.state)
        listOf(
            FileTransferState.Pending,
            FileTransferState.Transferring,
            FileTransferState.Interrupted,
            FileTransferState.Failed,
            FileTransferState.Cancelled,
        ).forEach {
            retainer.publish(completed.copy(state = it, bytesTransferred = 0, error = FileTransferFailure.Disconnected, canCancel = true))
            assertEquals(completed, retainer.snapshots.first().single())
        }
        retainer.interruptActive()
        assertEquals(completed, retainer.snapshots.first().single())
    }

    @Test
    fun interruptedReceiverSnapshotCanBecomeCancelledWithoutReviving() = runBlocking {
        val retainer = FileTransferSnapshots("native")
        val progress = FileTransferProgress("owned-receiver", 5, 31, fileName = "receiver.bin", canCancel = true)
        retainer.publish(progress)
        retainer.interruptActive()
        val interrupted = retainer.snapshots.first().single()
        retainer.publish(progress.copy(state = FileTransferState.Cancelling))
        assertEquals(interrupted, retainer.snapshots.first().single())
        retainer.publish(progress.copy(state = FileTransferState.Cancelled))
        val cancelled = retainer.snapshots.first().single()
        assertEquals(FileTransferState.Cancelled, cancelled.state)
        assertFalse(cancelled.canCancel)
        retainer.publish(progress.copy(state = FileTransferState.Completed))
        assertEquals(cancelled, retainer.snapshots.first().single())
    }
}
