package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaIconSize
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.components.LuminaDialogFrame
import com.lumina.ui.components.OmarchyOutlinedButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionTransferState
import com.lumina.ui.viewmodel.formatFileTransferProgress
import org.jetbrains.compose.resources.stringResource

/** A compact history entry; the modal owns transfer actions without resizing the remote picture. */
@Composable
internal fun SessionFileTransferTray(
    transfers: SessionTransferState,
    connection: SessionConnectionState,
    input: SessionInputState,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    onCancel: (String) -> Unit,
    onRetryUpload: () -> Unit,
    onRetryDownload: () -> Unit,
    onDismissTransfer: (String) -> Unit,
    onShowReceivedFiles: (() -> Unit)? = null,
    onExportReceivedFile: ((String) -> Unit)? = null,
    folderSaveSupported: Boolean = false,
    onRetrySavingDownloads: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val l10nFileTransfers = stringResource(Res.string.session_file_transfers)
    val localizedFileTransfers = stringResource(Res.string.ui_file_transfers_d65ed3)

    if (transfers.fileTransfers.isEmpty()) {
        LaunchedEffect(expanded) { if (expanded) onExpandedChange(false) }
        return
    }
    val latest = transfers.fileTransfers.lastOrNull { !it.state.isTerminal } ?: transfers.fileTransfers.last()
    val status = formatFileTransferProgress(latest).asString()
    OmarchyOutlinedButton(
        onClick = { onExpandedChange(true) },
        modifier = modifier.widthIn(max = 320.dp).fillMaxWidth().heightIn(min = 56.dp)
            .semantics {
                contentDescription = localizedFileTransfers
                stateDescription = status
            },
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
                if (latest.direction == TransferDirection.DOWNLOAD) OmarchyHomeIcons.Download else OmarchyHomeIcons.Upload,
                null,
                Modifier.size(LuminaIconSize.Medium),
            )
            Column(Modifier.weight(1f, fill = false)) {
                Text(
                    l10nFileTransfers.fill(transfers.fileTransfers.size),
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(status, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    if (expanded) {
        LuminaDialogFrame(
            title = { Text(stringResource(Res.string.ui_file_transfers_d65ed3), style = MaterialTheme.typography.titleMedium) },
            onDismiss = { onExpandedChange(false) },
            maxPanelWidth = 680.dp,
            scrollContent = false,
        ) {
            SessionFileTransfers(
                connection = connection,
                input = input,
                transfers = transfers,
                onCancel = onCancel,
                onRetryUpload = onRetryUpload,
                onRetryDownload = onRetryDownload,
                onDismiss = onDismissTransfer,
                onShowReceivedFiles = onShowReceivedFiles,
                onExportReceivedFile = onExportReceivedFile,
                folderSaveSupported = folderSaveSupported,
                onRetrySavingDownloads = onRetrySavingDownloads,
            )
        }
    }
}
