package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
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
import com.lumina.engine.files.ReceivedCatalogRecovery
import com.lumina.engine.protocol.TransferItemKind
import com.lumina.ui.components.LuminaDialogFrame
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.ReceivedFileHistoryEntry

/** Local receipt actions remain useful after the remote session's screen is gone. */
@Composable
internal fun ReceivedFilesHistoryDialog(
    entries: List<ReceivedFileHistoryEntry>,
    exportingTokens: Set<String>,
    onSave: ((String) -> Unit)?,
    onCancelSave: (String) -> Unit,
    onDismissFile: (String) -> Unit,
    onShowReceivedFiles: (() -> Unit)? = null,
    canSaveEntry: (ReceivedFileHistoryEntry) -> Boolean = { true },
    recovery: ReceivedCatalogRecovery = ReceivedCatalogRecovery(loading = false),
    onRecover: (() -> Unit)? = null,
    onRetryFinishing: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val recoveryError = recovery.error
    LuminaDialogFrame(
        title = { Text("Received files", style = MaterialTheme.typography.titleMedium) },
        onDismiss = onClose,
        maxPanelWidth = 680.dp,
        scrollContent = false,
    ) {
        if (onShowReceivedFiles != null) {
            OmarchyTextButton(onClick = onShowReceivedFiles, modifier = Modifier.heightIn(min = 48.dp)) {
                Text("Open received folder")
            }
        }
        if (recovery.loading || recoveryError != null || recovery.pendingCount > 0) {
            Column(Modifier.fillMaxWidth().heightIn(min = 72.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (recovery.loading) {
                    Text("Restoring received files…", style = MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (recoveryError != null) {
                    Text(recoveryError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                } else if (recovery.retryableCount > 0) {
                    Text(
                        "Couldn't finish ${recovery.retryableCount} downloads. Try again, or remove saved files from this history to make room.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                } else {
                    Text("Finishing ${recovery.pendingCount} downloads…", style = MaterialTheme.typography.bodySmall)
                }
                val retry = if (recovery.retryableCount > 0) onRetryFinishing else onRecover
                if (!recovery.loading && retry != null && (recoveryError != null || recovery.retryableCount > 0)) {
                    OmarchyTextButton(onClick = retry, modifier = Modifier.heightIn(min = 48.dp)) { Text("Try again") }
                }
            }
        }
        if (entries.isEmpty() && !recovery.loading && recoveryError == null && recovery.pendingCount == 0) {
            Text("No received files", style = MaterialTheme.typography.titleSmall)
            Text("Files and folders you download will appear here.", style = MaterialTheme.typography.bodySmall)
        } else if (entries.isNotEmpty()) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(entries.asReversed(), key = { it.token }) { entry ->
                    val saving = entry.token in exportingTokens
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(entry.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (entry.receiptUnavailable) {
                                "${entry.hostName.ifBlank { "Computer" }} · Save unavailable"
                            } else {
                                "${entry.hostName.ifBlank { "Computer" }} · ${receivedFileSize(entry.size)}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (saving) {
                                OmarchyTextButton(onClick = { onCancelSave(entry.token) }, modifier = Modifier.heightIn(min = 48.dp)) {
                                    Text("Cancel save")
                                }
                            }
                            if (onSave != null && canSaveEntry(entry)) {
                                OmarchyTextButton(
                                    onClick = { onSave(entry.token) },
                                    enabled = !saving,
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Text(
                                        if (saving) {
                                            "Saving…"
                                        } else if (entry.receiptUnavailable) {
                                            "Retry save…"
                                        } else if (entry.itemKind ==
                                            TransferItemKind.Folder
                                        ) {
                                            "Save folder…"
                                        } else {
                                            "Save file…"
                                        },
                                    )
                                }
                            }
                            IconButton(onClick = { onDismissFile(entry.token) }, modifier = Modifier.size(48.dp)) {
                                Icon(OmarchyHomeIcons.Close, "Remove from history", Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun receivedFileSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}
