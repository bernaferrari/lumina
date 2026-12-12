package com.lumina.ui.components.session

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
import androidx.compose.material3.ButtonDefaults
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
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyOutlinedButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.platform.ReceivedFileHistoryEntry
import com.lumina.ui.platform.displayFileName
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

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
    val l10nTryAgain = stringResource(Res.string.ux_try_again)
    val l10nSomeFilesCouldnT = stringResource(Res.string.session_some_files_couldn_t_be_listed)
    val localizedSomeDownloadsDidnTFinish = stringResource(Res.string.ui_some_downloads_didn_t_finish_8084f8)
    val localizedTryAgainToFinishThem = stringResource(Res.string.ui_try_again_to_finish_them_47bf96)
    val localizedNoReceivedFiles = stringResource(Res.string.ui_no_received_files_260dc5)
    val localizedFilesAndFoldersYouTakeFromAnotherComputerS =
        stringResource(Res.string.ui_files_and_folders_you_take_from_another_computer_s_9505b1)

    val recoveryError = recovery.error
    val colors = MaterialTheme.colorScheme
    LuminaDialogFrame(
        title = { Text(stringResource(Res.string.ui_received_files_0d5314), style = MaterialTheme.typography.titleMedium) },
        onDismiss = onClose,
        maxPanelWidth = 600.dp,
        scrollContent = false,
        footer = onShowReceivedFiles?.let { open ->
            {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    OmarchyOutlinedButton(onClick = open, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(OmarchyHomeIcons.Folder, null, Modifier.size(LuminaIconSize.Small))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(Res.string.ui_open_received_folder_f23ca5))
                    }
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val retry = if (recovery.retryableCount > 0) onRetryFinishing else onRecover
            if (entries.isEmpty()) {
                // With nothing listed, the state is the whole dialog: one calm message, one action.
                when {
                    recovery.loading -> CenteredState(
                        icon = OmarchyHomeIcons.Download,
                        title = stringResource(Res.string.received_files_loading),
                        body = null,
                        progress = true,
                    )
                    recovery.retryableCount > 0 -> CenteredState(
                        icon = OmarchyHomeIcons.Warning,
                        title = localizedSomeDownloadsDidnTFinish,
                        body = localizedTryAgainToFinishThem,
                        action = retry?.let { l10nTryAgain to it },
                    )
                    recoveryError != null -> CenteredState(
                        icon = OmarchyHomeIcons.Warning,
                        title = stringResource(Res.string.received_files_load_failed),
                        body = stringResource(Res.string.received_files_retry_loading),
                        action = onRecover?.let { l10nTryAgain to it },
                    )
                    recovery.pendingCount > 0 -> CenteredState(
                        icon = OmarchyHomeIcons.Download,
                        title = stringResource(Res.string.received_files_finishing, recovery.pendingCount),
                        body = null,
                        progress = true,
                    )
                    else -> CenteredState(
                        icon = OmarchyHomeIcons.Download,
                        title = localizedNoReceivedFiles,
                        body = localizedFilesAndFoldersYouTakeFromAnotherComputerS,
                    )
                }
            } else {
                val retryNotice = retry?.let { l10nTryAgain to it }
                when {
                    recovery.loading -> Notice(stringResource(Res.string.received_files_loading), progress = true)
                    recoveryError != null -> Notice(
                        l10nSomeFilesCouldnT,
                        action = retryNotice,
                    )
                    recovery.retryableCount > 0 -> Notice(
                        pluralStringResource(Res.plurals.sui_downloads_did_not_finish, recovery.retryableCount, recovery.retryableCount),
                        action = retryNotice,
                    )
                    recovery.pendingCount > 0 -> Notice(
                        stringResource(Res.string.received_files_finishing, recovery.pendingCount),
                        progress = true,
                    )
                }
                val newestFirst = entries.asReversed()
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = 380.dp)
                        .border(1.dp, colors.outlineVariant, LuminaCorners.Pane),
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

/** The dialog's only content when nothing is listed: an icon, a title, a line, one action. */
@Composable
private fun CenteredState(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    body: String?,
    progress: Boolean = false,
    action: Pair<String, () -> Unit>? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(vertical = 28.dp, horizontal = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(LuminaIconSize.Hero), tint = colors.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.titleSmall, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        body?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        if (progress) LinearProgressIndicator(Modifier.padding(top = 8.dp).width(160.dp))
        action?.let { (label, run) ->
            Spacer(Modifier.size(4.dp))
            OmarchyButton(onClick = run, modifier = Modifier.heightIn(min = 48.dp), shape = LuminaCorners.Pane) {
                Text(label)
            }
        }
    }
}

/** A slim line above the list: what's going on, and the one action that resolves it. */
@Composable
private fun Notice(message: String, progress: Boolean = false, action: Pair<String, () -> Unit>? = null) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!progress) Icon(OmarchyHomeIcons.Warning, null, Modifier.size(LuminaIconSize.Small), tint = colors.error)
            Text(message, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            action?.let { (label, run) -> OmarchyTextButton(onClick = run, modifier = Modifier.heightIn(min = 48.dp)) { Text(label) } }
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
    val l10nSaveDidnTFinish = stringResource(Res.string.session_save_didn_t_finish)
    val l10nSaving = stringResource(Res.string.session_saving)
    val l10nRetrySave = stringResource(Res.string.session_retry_save)
    val l10nSaveFolder = stringResource(Res.string.session_save_folder)
    val l10nSaveFile = stringResource(Res.string.session_save_file)
    val localizedRemoveFromHistory = stringResource(Res.string.ui_remove_from_history_5c3f6c)

    val colors = MaterialTheme.colorScheme
    val folder = entry.itemKind == TransferItemKind.Folder
    val details: @Composable (Modifier) -> Unit = { modifier ->
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(
                if (folder) OmarchyHomeIcons.Folder else OmarchyHomeIcons.File,
                null,
                Modifier.size(LuminaIconSize.Medium),
                tint = colors.onSurfaceVariant,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(entry.displayFileName(), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    stringResource(
                        Res.string.sui_value_pair,
                        entry.hostName.ifBlank { stringResource(Res.string.home_computer) },
                        if (entry.receiptUnavailable) l10nSaveDidnTFinish else receivedFileSize(entry.size),
                    ),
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
            OmarchyTextButton(onClick = onCancelSave, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(Res.string.ui_cancel_save_766fb0))
            }
        }
        if (onSave != null) {
            OmarchyTextButton(onClick = onSave, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(
                    when {
                        saving -> l10nSaving
                        entry.receiptUnavailable -> l10nRetrySave
                        folder -> l10nSaveFolder
                        else -> l10nSaveFile
                    },
                )
            }
        }
        IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
            Icon(OmarchyHomeIcons.Close, localizedRemoveFromHistory, Modifier.size(LuminaIconSize.Small), tint = colors.onSurfaceVariant)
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

@Composable
private fun receivedFileSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> stringResource(Res.string.msg_mb, bytes / 1_000_000)
    bytes >= 1_000 -> stringResource(Res.string.msg_kb, bytes / 1_000)
    else -> stringResource(Res.string.msg_bytes, bytes)
}
