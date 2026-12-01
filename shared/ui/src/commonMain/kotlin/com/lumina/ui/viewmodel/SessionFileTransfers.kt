package com.lumina.ui.viewmodel

import com.lumina.engine.protocol.FileTransferFailure
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.res.*
import com.lumina.ui.res.Res
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import org.jetbrains.compose.resources.StringResource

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

internal fun formatFileTransferProgress(progress: FileTransferProgress): UiText {
    val folder = progress.itemKind == com.lumina.engine.protocol.TransferItemKind.Folder
    fun pick(file: StringResource, folderVariant: StringResource) = if (folder) folderVariant else file
    val name: UiText = progress.fileName.takeIf { it.isNotBlank() }?.let(::verbatim)
        ?: uiText(pick(Res.string.msg_file, Res.string.common_folder))
    return when (progress.state) {
        FileTransferState.Pending -> uiText(Res.string.msg_preparing, name)
        FileTransferState.WaitingForReceiver -> uiText(Res.string.msg_finishing, name)
        FileTransferState.SavingReceivedFile -> if (progress.error == null) {
            uiText(Res.string.msg_finishing_download, name)
        } else {
            uiText(Res.string.msg_couldn_t_save_try_saving_again, name)
        }
        FileTransferState.Cancelling -> uiText(Res.string.msg_stopping, name)
        FileTransferState.Completed -> if (progress.folderConfirmation ==
            com.lumina.engine.protocol.FolderConfirmation.PublishedUnconfirmed
        ) {
            uiText(Res.string.msg_saved_check_the_destination_confirmation_failed, name)
        } else {
            uiText(Res.string.msg_complete, name)
        }
        FileTransferState.Cancelled -> uiText(Res.string.msg_cancelled, name)
        FileTransferState.Interrupted ->
            uiText(pick(Res.string.msg_xfer_interrupted_file, Res.string.msg_xfer_interrupted_folder), name)
        FileTransferState.Failed -> uiText(Res.string.msg_xfer_failed, name, fileTransferFailureMessage(progress.error, folder))
        FileTransferState.Transferring -> {
            val total = progress.totalBytes
            val transferred = progress.bytesTransferred.coerceAtLeast(0)
            // A full byte count still awaits the receiver's explicit completion.
            val amount = if (total > 0) {
                val percent = (transferred.toDouble() * 100 / total).toInt().coerceIn(0, 100)
                uiText(Res.string.msg_of, percent, formatBytes(transferred), formatBytes(total))
            } else {
                formatBytes(transferred)
            }
            uiText(
                if (progress.direction == TransferDirection.DOWNLOAD) Res.string.msg_xfer_receiving else Res.string.msg_xfer_sending,
                name,
                amount,
            )
        }
    }
}

private fun fileTransferFailureMessage(error: FileTransferFailure?, folder: Boolean): UiText {
    fun pick(file: StringResource, folderVariant: StringResource) = uiText(if (folder) folderVariant else file)
    return when (error) {
        FileTransferFailure.PermissionDenied -> uiText(Res.string.msg_file_access_denied_check_the_computer)
        FileTransferFailure.DestinationUnavailable -> uiText(Res.string.msg_folder_unavailable_choose_another_folder)
        FileTransferFailure.DestinationExists -> pick(Res.string.msg_xfer_exists_file, Res.string.msg_xfer_exists_folder)
        FileTransferFailure.SourceReadFailed -> pick(Res.string.msg_xfer_read_failed_file, Res.string.msg_xfer_read_failed_folder)
        FileTransferFailure.WriteFailed -> pick(Res.string.msg_xfer_write_failed_file, Res.string.msg_xfer_write_failed_folder)
        FileTransferFailure.Incomplete -> pick(Res.string.msg_xfer_incomplete_file, Res.string.msg_xfer_incomplete_folder)
        FileTransferFailure.PeerUpdateRequired -> uiText(Res.string.msg_update_lumina_on_the_other_computer)
        FileTransferFailure.Disconnected -> pick(Res.string.msg_xfer_disconnected_file, Res.string.msg_xfer_disconnected_folder)
        FileTransferFailure.TimedOut -> pick(Res.string.msg_xfer_timed_out_file, Res.string.msg_xfer_timed_out_folder)
        FileTransferFailure.InvalidResponse, null -> pick(Res.string.msg_xfer_invalid_file, Res.string.msg_xfer_invalid_folder)
    }
}

private fun formatBytes(bytes: Long): UiText = when {
    bytes >= 1_000_000 -> uiText(Res.string.msg_mb, bytes / 1_000_000)
    bytes >= 1_000 -> uiText(Res.string.msg_kb, bytes / 1_000)
    else -> uiText(Res.string.msg_bytes, bytes)
}
