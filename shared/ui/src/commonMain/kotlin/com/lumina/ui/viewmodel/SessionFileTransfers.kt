package com.lumina.ui.viewmodel

import com.lumina.engine.protocol.FileTransferFailure
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection

internal fun mergeFileTransfers(
    previous: List<FileTransferProgress>,
    updates: List<FileTransferProgress>,
    dismissed: Set<String>,
): List<FileTransferProgress> {
    val latest = updates.associateBy { it.transferId }
    val merged = (
        previous.map { current ->
            val update = latest[current.transferId]
            when {
                update == null -> current
                current.state.isTerminal && current.state != FileTransferState.Interrupted -> current
                current.state.isTerminal && !update.state.isTerminal -> current
                current.state == FileTransferState.Cancelling && !update.state.isTerminal -> current
                else -> update
            }
        } + updates.filter { update -> previous.none { it.transferId == update.transferId } }
        )
        .filterNot { it.transferId in dismissed }
    val active = merged.filterNot { it.state.isTerminal }.takeLast(16)
    val completed = merged.filter { it.state.isTerminal }.takeLast(16 - active.size)
    val retainedIds = (active + completed).mapTo(mutableSetOf()) { it.transferId }
    return merged.filter { it.transferId in retainedIds }
}

internal fun interruptFileTransfers(transfers: List<FileTransferProgress>) = transfers.map {
    if (it.state == FileTransferState.Completed || it.state == FileTransferState.SavingReceivedFile) {
        it
    } else if (it.state.isTerminal) {
        it.copy(receivedFileToken = null, receivedFolderToken = null, folderConfirmation = null)
    } else {
        it.copy(
            state = FileTransferState.Interrupted,
            error = FileTransferFailure.Disconnected,
            receivedFileToken = null,
            receivedFolderToken = null,
            folderConfirmation = null,
        )
    }
}

internal fun formatFileTransferProgress(progress: FileTransferProgress): String {
    val folder = progress.itemKind == com.lumina.engine.protocol.TransferItemKind.Folder
    val item = if (folder) "folder" else "file"
    val name = progress.fileName.ifBlank { if (folder) "Folder" else "File" }
    return when (progress.state) {
        FileTransferState.Pending -> "Preparing $name…"
        FileTransferState.WaitingForReceiver -> "Finishing $name…"
        FileTransferState.SavingReceivedFile -> if (progress.error == null) {
            "$name · Finishing download…"
        } else {
            "$name · Couldn't finish. Open Received files and retry."
        }
        FileTransferState.Cancelling -> "Stopping $name…"
        FileTransferState.Completed -> if (progress.folderConfirmation ==
            com.lumina.engine.protocol.FolderConfirmation.PublishedUnconfirmed
        ) {
            "$name · Saved. Check the destination; confirmation failed."
        } else {
            "$name · Complete"
        }
        FileTransferState.Cancelled -> "$name · Cancelled"
        FileTransferState.Interrupted -> "$name · Interrupted. Select the $item to try again."
        FileTransferState.Failed -> "$name · ${fileTransferFailureMessage(progress.error, item)}"
        FileTransferState.Transferring -> {
            val action = if (progress.direction == TransferDirection.DOWNLOAD) "Receiving" else "Sending"
            val total = progress.totalBytes
            val transferred = progress.bytesTransferred.coerceAtLeast(0)
            // A full byte count still awaits the receiver's explicit completion.
            val amount = if (total > 0) {
                val percent = (transferred.toDouble() * 100 / total).toInt().coerceIn(0, 100)
                "$percent% · ${formatBytes(transferred)} of ${formatBytes(total)}"
            } else {
                formatBytes(transferred)
            }
            "$action $name · $amount"
        }
    }
}

private fun fileTransferFailureMessage(error: FileTransferFailure?, item: String): String = when (error) {
    FileTransferFailure.PermissionDenied -> "File access denied. Check the computer's permissions."
    FileTransferFailure.DestinationUnavailable -> "Folder unavailable. Choose another folder."
    FileTransferFailure.DestinationExists -> "${item.replaceFirstChar {
        it.uppercase()
    }} already exists. Rename it or choose another folder."
    FileTransferFailure.SourceReadFailed -> "Couldn't read this $item. Select it again."
    FileTransferFailure.WriteFailed -> "Couldn't save the $item. Check free space and folder access."
    FileTransferFailure.Incomplete -> "Transfer interrupted. Select the $item to try again."
    FileTransferFailure.PeerUpdateRequired -> "Update Lumina on the other computer to transfer files."
    FileTransferFailure.Disconnected -> "Connection interrupted. Reconnect and select the $item again."
    FileTransferFailure.TimedOut -> "Transfer timed out. Select the $item to try again."
    FileTransferFailure.InvalidResponse, null -> "Couldn't transfer this $item. Try again."
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}
