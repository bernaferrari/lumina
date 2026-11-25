package com.lumina.engine.protocol

import com.lumina.engine.quality.QualityLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class NativeDownloadReceipt(val bytes: Long, val token: String?)

/** Retains terminal results; stale progress cannot revive an operation after disconnect. */
internal class FileTransferSnapshots(private val idPrefix: String) {
    private val lock = QualityLock()
    private val state = MutableStateFlow<List<FileTransferProgress>>(emptyList())
    val snapshots: StateFlow<List<FileTransferProgress>> = state.asStateFlow()
    private val instanceId = nextInstanceId()
    private var sequence = 0L

    fun publish(progress: FileTransferProgress) = lock.withLock {
        val previous = state.value.firstOrNull { it.transferId == progress.transferId }
        if (previous?.state?.isTerminal == true &&
            (
                previous.state != FileTransferState.Interrupted ||
                    !progress.state.isTerminal ||
                    progress.state == FileTransferState.Interrupted
                )
        ) {
            return@withLock
        }
        val merged = progress.copy(
            fileName = progress.fileName.ifEmpty { previous?.fileName.orEmpty() },
            canCancel = progress.canCancel && !progress.state.isTerminal,
        )
        val values = state.value.filterNot { it.transferId == progress.transferId }.toMutableList()
        while (values.size >= 64) {
            val terminal = values.indexOfFirst { it.state.isTerminal }
            check(terminal >= 0) { "Too many active file transfers" }
            values.removeAt(terminal)
        }
        state.value = values + merged
    }

    fun publishAll(transfers: List<FileTransferProgress>) {
        transfers.forEach(::publish)
    }

    fun interruptActive() = lock.withLock {
        state.value = state.value.map {
            if (it.state.isTerminal || it.state == FileTransferState.SavingReceivedFile) {
                it
            } else {
                it.copy(
                    state = FileTransferState.Interrupted,
                    error = FileTransferFailure.Disconnected,
                    canCancel = false,
                )
            }
        }
    }

    private companion object {
        val instanceLock = QualityLock()
        var instanceSequence = 0L

        fun nextInstanceId(): Long = instanceLock.withLock {
            check(instanceSequence < Long.MAX_VALUE) { "Transfer owner identity exhausted" }
            ++instanceSequence
        }
    }

    /** Blocking SFTP/share calls expose success only after their real operation returns. */
    suspend fun blockingTransfer(
        fileName: String,
        direction: TransferDirection,
        operation: suspend () -> Long,
    ): Result<FileTransferHandle> = recordTransfer(fileName, direction) { NativeDownloadReceipt(operation(), null) }

    suspend fun blockingDownload(fileName: String, operation: suspend () -> NativeDownloadReceipt): Result<FileTransferHandle> =
        recordTransfer(fileName, TransferDirection.DOWNLOAD, operation)

    private suspend fun recordTransfer(
        fileName: String,
        direction: TransferDirection,
        operation: suspend () -> NativeDownloadReceipt,
    ): Result<FileTransferHandle> {
        val id = lock.withLock {
            check(sequence < Long.MAX_VALUE) { "Transfer identity exhausted" }
            "$idPrefix-$instanceId-${++sequence}"
        }
        publish(FileTransferProgress(id, 0, 0, state = FileTransferState.Pending, fileName = fileName, direction = direction))
        return try {
            val receipt = operation()
            publish(
                FileTransferProgress(
                    id,
                    receipt.bytes,
                    receipt.bytes,
                    state = FileTransferState.Completed,
                    fileName = fileName,
                    direction = direction,
                    receivedFileToken = receipt.token,
                ),
            )
            Result.success(FileTransferHandle(id, receipt.bytes))
        } catch (cancelled: CancellationException) {
            // The underlying blocking API has no cancellation primitive. Do not claim remote cancellation.
            publish(
                FileTransferProgress(
                    id,
                    0,
                    0,
                    state = FileTransferState.Interrupted,
                    error = FileTransferFailure.Disconnected,
                    fileName = fileName,
                    direction = direction,
                ),
            )
            throw cancelled
        } catch (error: Throwable) {
            publish(
                FileTransferProgress(
                    id,
                    0,
                    0,
                    state = FileTransferState.Failed,
                    error = FileTransferFailure.WriteFailed,
                    fileName = fileName,
                    direction = direction,
                ),
            )
            Result.failure(error)
        }
    }
}
