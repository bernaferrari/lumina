package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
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
import com.lumina.ui.components.OmarchyOutlinedButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.ReceivedFileHistoryEntry

/**
 * Files and folders received from other computers. Local receipt actions remain useful
 * after the remote session's screen is gone. Laid out like the computer list: one
 * framed group of rows, each with its actions inline, and problems as a notice that
 * carries its own fix.
 */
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
    val colors = MaterialTheme.colorScheme
    LuminaDialogFrame(
        title = { Text("Received files", style = MaterialTheme.typography.titleMedium) },
        onDismiss = onClose,
        maxPanelWidth = 600.dp,
        scrollContent = false,
        footer = onShowReceivedFiles?.let { open ->
            {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OmarchyOutlinedButton(onClick = open, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(OmarchyHomeIcons.Folder, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Open received folder")
                    }
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val retry = if (recovery.retryableCount > 0) onRetryFinishing else onRecover
            when {
                recovery.loading -> Notice(
                    message = "Loading received files…",
                    tone = colors.onSurfaceVariant,
                    progress = true,
                )
                recoveryError != null -> Notice(
                    message = recoveryError,
                    tone = colors.error,
                    action = retry?.let { "Try again" to it },
                )
                recovery.retryableCount > 0 -> Notice(
                    message = "${recovery.retryableCount} downloads didn’t finish. Try again, or remove saved files below to make room.",
                    tone = colors.error,
                    action = retry?.let { "Try again" to it },
                )
                recovery.pendingCount > 0 -> Notice(
                    message = "Finishing ${recovery.pendingCount} downloads…",
                    tone = colors.onSurfaceVariant,
                    progress = true,
                )
            }
            if (entries.isEmpty() && !recovery.loading && recoveryError == null && recovery.pendingCount == 0) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(OmarchyHomeIcons.Download, null, Modifier.size(28.dp), tint = colors.onSurfaceVariant)
                    Text("No received files", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Files and folders you take from another computer show up here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            } else if (entries.isNotEmpty()) {
                val newestFirst = entries.asReversed()
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 380.dp)
                        .border(1.dp, colors.outlineVariant, RoundedCornerShape(4.dp)),
                ) {
                    itemsIndexed(newestFirst, key = { _, entry -> entry.token }) { index, entry ->
                        if (index > 0) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                        ReceivedFileRow(
                            entry = entry,
                            saving = entry.token in exportingTokens,
                            onSave = onSave?.takeIf { canSaveEntry(entry) }?.let { save -> { save(entry.token) } },
                            onCancelSave = { onCancelSave(entry.token) },
                            onDismiss = { onDismissFile(entry.token) },
                        )
                    }
                }
            }
        }
    }
}

/** A state worth knowing about, with the one action that resolves it beside it. */
@Composable
private fun Notice(
    message: String,
    tone: androidx.compose.ui.graphics.Color,
    progress: Boolean = false,
    action: Pair<String, () -> Unit>? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth()
            .background(tone.copy(alpha = 0.08f), RoundedCornerShape(4.dp))
            .border(1.dp, tone.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val inline = maxWidth >= 420.dp
            val button: @Composable () -> Unit = {
                action?.let { (label, run) ->
                    OmarchyOutlinedButton(onClick = run, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (!progress) Icon(OmarchyHomeIcons.Warning, null, Modifier.size(18.dp), tint = tone)
                    Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurface)
                    if (inline) button()
                }
                // Narrow windows give the fix its own line rather than squeezing it.
                if (!inline && action != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { button() }
            }
        }
        if (progress) LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun ReceivedFileRow(
    entry: ReceivedFileHistoryEntry,
    saving: Boolean,
    onSave: (() -> Unit)?,
    onCancelSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val folder = entry.itemKind == TransferItemKind.Folder
    val details: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(if (folder) OmarchyHomeIcons.Folder else OmarchyHomeIcons.File, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.fileName, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "${entry.hostName.ifBlank { "Computer" }} · " +
                        if (entry.receiptUnavailable) "Save didn’t finish" else receivedFileSize(entry.size),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.receiptUnavailable) colors.error else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    val actions: @Composable () -> Unit = {
        if (saving) {
            OmarchyTextButton(onClick = onCancelSave, modifier = Modifier.heightIn(min = 48.dp)) { Text("Cancel save") }
        }
        if (onSave != null) {
            OmarchyTextButton(onClick = onSave, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(
                    when {
                        saving -> "Saving…"
                        entry.receiptUnavailable -> "Retry save…"
                        folder -> "Save folder…"
                        else -> "Save file…"
                    },
                )
            }
        }
        IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
            Icon(OmarchyHomeIcons.Close, "Remove from history", Modifier.size(16.dp), tint = colors.onSurfaceVariant)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Wide rows keep their actions inline; narrow ones (or large text) put them
        // under the name, so no action is ever squeezed out of reach.
        if (maxWidth >= 460.dp) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                details(Modifier.weight(1f))
                actions()
            }
        } else {
            Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 4.dp)) {
                details(Modifier.fillMaxWidth().padding(end = 10.dp))
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) { actions() }
            }
        }
    }
}

private fun receivedFileSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> "${bytes / 1_000_000} MB"
    bytes >= 1_000 -> "${bytes / 1_000} KB"
    else -> "$bytes B"
}
