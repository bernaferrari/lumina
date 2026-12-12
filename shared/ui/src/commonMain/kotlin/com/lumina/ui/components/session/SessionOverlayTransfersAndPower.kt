package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.protocol.TransferItemKind
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.res.file_transfer_retry_saving
import com.lumina.ui.res.power_confirm
import com.lumina.ui.res.power_lock
import com.lumina.ui.res.power_lock_description
import com.lumina.ui.res.power_logoff
import com.lumina.ui.res.power_logoff_description
import com.lumina.ui.res.power_reboot
import com.lumina.ui.res.power_reboot_description
import com.lumina.ui.res.power_shutdown
import com.lumina.ui.res.power_shutdown_description
import com.lumina.ui.res.session_choose_another_file
import com.lumina.ui.res.session_open_remote_files
import com.lumina.ui.res.session_preparing
import com.lumina.ui.res.session_save_file
import com.lumina.ui.res.session_save_folder
import com.lumina.ui.res.ui_dismiss_transfer_dd5203
import com.lumina.ui.res.ui_open_received_folder_f23ca5
import com.lumina.ui.res.ui_remote_power_ef9ced
import com.lumina.ui.res.ui_the_host_only_runs_these_if_it_allowed_remote_be79ff
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionTransferState
import com.lumina.ui.viewmodel.formatFileTransferProgress
import org.jetbrains.compose.resources.stringResource

/** Bounded transfer history; completion comes from the receiver, never from a full meter. */
@Composable
internal fun SessionFileTransfers(
    connection: SessionConnectionState,
    input: SessionInputState,
    transfers: SessionTransferState,
    onCancel: (String) -> Unit,
    onRetryUpload: () -> Unit,
    onRetryDownload: () -> Unit,
    onDismiss: (String) -> Unit,
    onShowReceivedFiles: (() -> Unit)? = null,
    onExportReceivedFile: ((String) -> Unit)? = null,
    folderSaveSupported: Boolean = false,
    onRetrySavingDownloads: (() -> Unit)? = null,
) {
    val l10nOpenRemoteFiles = stringResource(Res.string.session_open_remote_files)
    val l10nChooseAnotherFile = stringResource(Res.string.session_choose_another_file)
    val l10nPreparing = stringResource(Res.string.session_preparing)
    val l10nSaveFolder = stringResource(Res.string.session_save_folder)
    val l10nSaveFile = stringResource(Res.string.session_save_file)
    LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(max = 240.dp)) {
        if (onShowReceivedFiles != null &&
            transfers.fileTransfers.any {
                it.direction == TransferDirection.DOWNLOAD && it.state == FileTransferState.Completed
            }
        ) {
            item(key = -1) {
                OmarchyTextButton(onClick = onShowReceivedFiles, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(Res.string.ui_open_received_folder_f23ca5))
                }
            }
        }
        items(transfers.fileTransfers, key = { it.transferId }) { transfer ->
            val savingFailed = transfer.state == FileTransferState.SavingReceivedFile && transfer.error != null
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        formatFileTransferProgress(transfer).asString(),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        color = if (transfer.state == FileTransferState.Failed ||
                            transfer.state == FileTransferState.Interrupted ||
                            savingFailed
                        ) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    if (!transfer.state.isTerminal && transfer.canCancel) {
                        OmarchyTextButton(
                            onClick = { onCancel(transfer.transferId) },
                            modifier = Modifier.heightIn(min = 48.dp),
                            enabled = transfer.state != FileTransferState.Cancelling,
                        ) { Text(stringResource(Res.string.cancel)) }
                    }
                    if (savingFailed && transfer.direction == TransferDirection.DOWNLOAD && onRetrySavingDownloads != null) {
                        // The receiver already owns these bytes. Retrying publication is local,
                        // so it remains available without a connection or remote file permission.
                        OmarchyTextButton(onClick = onRetrySavingDownloads, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(Res.string.file_transfer_retry_saving))
                        }
                    }
                    if ((transfer.state == FileTransferState.Failed || transfer.state == FileTransferState.Interrupted) &&
                        connection.connectionStatus == ConnectionStatus.CONNECTED
                    ) {
                        OmarchyTextButton(
                            onClick = if (transfer.itemKind == TransferItemKind.Folder) {
                                onRetryDownload
                            } else if (transfer.direction == TransferDirection.UPLOAD) {
                                onRetryUpload
                            } else {
                                onRetryDownload
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            enabled = !connection.isGliffSession &&
                                SessionPermissionPolicy.checkFileTransfer(input.permissions) is PermissionDecision.Allow,
                        ) {
                            Text(
                                if (transfer.direction == TransferDirection.UPLOAD &&
                                    transfer.itemKind != TransferItemKind.Folder
                                ) {
                                    l10nChooseAnotherFile
                                } else {
                                    l10nOpenRemoteFiles
                                },
                            )
                        }
                    }
                    val folder = transfer.itemKind == TransferItemKind.Folder
                    val token = if (folder) transfer.receivedFolderToken else transfer.receivedFileToken
                    if (onExportReceivedFile != null &&
                        (!folder || folderSaveSupported) &&
                        token != null &&
                        transfer.state == FileTransferState.Completed &&
                        transfer.direction == TransferDirection.DOWNLOAD
                    ) {
                        val preparing = token in transfers.exportingReceivedFileTokens
                        OmarchyTextButton(
                            onClick = { onExportReceivedFile(token) },
                            enabled = !preparing,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                if (preparing) {
                                    l10nPreparing
                                } else if (folder) {
                                    l10nSaveFolder
                                } else {
                                    l10nSaveFile
                                },
                            )
                        }
                    }
                    if (transfer.state.isTerminal) {
                        IconButton(onClick = { onDismiss(transfer.transferId) }, modifier = Modifier.size(48.dp)) {
                            Icon(
                                OmarchyHomeIcons.Close,
                                contentDescription = stringResource(Res.string.ui_dismiss_transfer_dd5203),
                            )
                        }
                    }
                }
                if (!transfer.state.isTerminal && !savingFailed) {
                    if (transfer.totalBytes > 0 && transfer.state == FileTransferState.Transferring) {
                        LinearProgressIndicator(
                            progress = { (transfer.bytesTransferred.toDouble() / transfer.totalBytes).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

/** Human-readable label for a [PowerAction], shown in menus and dialogs. */
@Composable
internal fun powerActionLabel(action: PowerAction): String = when (action) {
    PowerAction.REBOOT -> stringResource(Res.string.power_reboot)
    PowerAction.SHUTDOWN -> stringResource(Res.string.power_shutdown)
    PowerAction.LOCK -> stringResource(Res.string.power_lock)
    PowerAction.LOGOFF -> stringResource(Res.string.power_logoff)
}

/** First step of the remote-power flow: pick which action to perform. */
@Composable
internal fun SessionPowerActionPicker(onDismiss: () -> Unit, onPick: (PowerAction) -> Unit) {
    OmarchyAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.ui_remote_power_ef9ced)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(Res.string.ui_the_host_only_runs_these_if_it_allowed_remote_be79ff),
                    style = MaterialTheme.typography.bodySmall,
                )
                PowerAction.entries.forEach { action ->
                    OmarchyTextButton(
                        onClick = { onPick(action) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(powerActionLabel(action))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { OmarchyTextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** Second step: confirm the chosen power action before dispatching it to the host. */
@Composable
internal fun SessionPowerActionConfirm(action: PowerAction, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    OmarchyAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.power_confirm, powerActionLabel(action))) },
        text = {
            Text(
                when (action) {
                    PowerAction.REBOOT -> stringResource(Res.string.power_reboot_description)
                    PowerAction.SHUTDOWN -> stringResource(Res.string.power_shutdown_description)
                    PowerAction.LOCK -> stringResource(Res.string.power_lock_description)
                    PowerAction.LOGOFF -> stringResource(Res.string.power_logoff_description)
                },
            )
        },
        confirmButton = {
            OmarchyTextButton(onClick = onConfirm) {
                Text(powerActionLabel(action))
            }
        },
        dismissButton = { OmarchyTextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}
