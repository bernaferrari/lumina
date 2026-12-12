package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.viewmodel.session.finderErrorText
import org.jetbrains.compose.resources.stringResource

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaRemoteFinderSheet(
    visible: Boolean,
    loading: Boolean,
    listing: RemoteDirectoryListing?,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onNavigateUp: () -> Unit,
    onOpenPath: (String) -> Unit,
    onDownloadFile: (RemoteFileEntry) -> Unit,
    onUploadHere: () -> Unit,
    folderTransferSupported: Boolean = false,
    onDownloadFolder: (RemoteFileEntry) -> Unit = {},
    onUploadFolder: () -> Unit = {},
) {
    val l10nHome = stringResource(Res.string.common_home)
    val l10nConnecting = stringResource(Res.string.common_connecting)
    val l10nCouldnTOpenFolder = stringResource(Res.string.common_couldn_t_open_folder)
    val l10nFolder = stringResource(Res.string.common_folder)
    val l10nOpenFolder = stringResource(Res.string.common_open_folder)
    val l10nDownloadFile = stringResource(Res.string.common_download_file)
    val l10nDownloadFolder = stringResource(Res.string.common_download_folder)
    val localizedLoadingRemoteFolder = stringResource(Res.string.ui_loading_remote_folder_5006f5)
    val localizedUploadFolderHere = stringResource(Res.string.ui_upload_folder_here_482b95)

    if (!visible) return

    LuminaToolSheet(title = stringResource(Res.string.common_remote_files), onDismiss = onDismiss) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (!listing?.parentPath.isNullOrBlank()) {
                IconButton(onClick = onNavigateUp, enabled = !loading) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Back,
                        contentDescription = stringResource(Res.string.ui_go_up_25874e),
                        Modifier.size(LuminaIconSize.Medium),
                    )
                }
            }
            Text(
                text = listing?.currentPath?.ifBlank { l10nHome } ?: l10nConnecting,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.StartEllipsis,
            )
            IconButton(onClick = onRefresh, enabled = !loading) {
                Icon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.Refresh,
                    contentDescription = stringResource(Res.string.ui_refresh_56e3ba),
                    Modifier.size(LuminaIconSize.Medium),
                )
            }
            IconButton(onClick = onUploadHere, enabled = !loading && listing != null && listing.error == null) {
                Icon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.Upload,
                    contentDescription = stringResource(Res.string.ui_upload_here_d075c2),
                    Modifier.size(LuminaIconSize.Medium),
                )
            }
            if (folderTransferSupported && listing?.folderTransfer?.let { it.version == 1 && it.upload } == true) {
                IconButton(
                    onClick = onUploadFolder,
                    enabled = !loading && listing.error == null && listing.currentPath.isNotBlank(),
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Folder,
                        localizedUploadFolderHere,
                        Modifier.size(LuminaIconSize.Medium),
                    )
                }
            }
        }
        if (!listing?.shortcuts.isNullOrEmpty()) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(listing.shortcuts, key = { it.id }) { shortcut ->
                    LuminaChip(
                        selected = listing.currentPath == shortcut.path,
                        enabled = !loading,
                        onClick = { onOpenPath(shortcut.path) },
                        label = shortcut.label,
                        leadingIcon = com.lumina.ui.components.home.OmarchyHomeIcons.Folder,
                    )
                }
            }
        }

        Box(Modifier.fillMaxWidth()) {
            when {
                loading && listing == null -> {
                    Row(
                        modifier =
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 120.dp)
                            .padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        LuminaLoadingIndicator()
                        Text(
                            text = stringResource(Res.string.ui_loading_remote_folder_afcf62),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    }
                }
                listing?.error != null -> {
                    LuminaErrorCard(
                        message = listing.error?.let { finderErrorText(it).asString() } ?: l10nCouldnTOpenFolder,
                        title = stringResource(Res.string.common_couldn_t_open_folder),
                        supportingText = null,
                        retryEnabled = !loading,
                        onRetry = onRefresh,
                        onDismiss = onDismiss,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                listing?.entries.isNullOrEmpty() && listing?.truncated != true -> {
                    LuminaDialogText(
                        stringResource(Res.string.ui_this_folder_is_empty_upload_a_file_or_open_anoth_6a24ca),
                        Modifier.padding(vertical = 12.dp),
                    )
                }
                else -> {
                    if (listing.truncated) {
                        LuminaDialogText(
                            stringResource(Res.string.protocol_finder_truncated),
                            Modifier.padding(vertical = 8.dp),
                        )
                    }
                    LuminaChoiceGroup {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 420.dp)) {
                            itemsIndexed(listing.entries, key = { _, entry -> entry.path }) { index, entry ->
                                if (index > 0) LuminaChoiceDivider()
                                val detail = if (entry.isDirectory) l10nFolder else formatRemoteFileSize(entry.sizeBytes)
                                val entryDescription = stringResource(Res.string.sui_name_detail, entry.name, detail)
                                LuminaChoiceRow(
                                    title = entry.name,
                                    enabled = !loading,
                                    detail = detail,
                                    modifier = Modifier.semantics {
                                        contentDescription = entryDescription
                                        onClick(label = if (entry.isDirectory) l10nOpenFolder else l10nDownloadFile, action = null)
                                    },
                                    icon =
                                    if (entry.isDirectory) {
                                        com.lumina.ui.components.home.OmarchyHomeIcons.Folder
                                    } else {
                                        com.lumina.ui.components.home.OmarchyHomeIcons.File
                                    },
                                    onClick = { if (entry.isDirectory) onOpenPath(entry.path) else onDownloadFile(entry) },
                                    trailing = {
                                        if (entry.isDirectory &&
                                            folderTransferSupported &&
                                            listing.folderTransfer?.let { it.version == 1 && it.download } == true
                                        ) {
                                            IconButton(
                                                onClick = { onDownloadFolder(entry) },
                                                enabled = !loading,
                                                modifier = Modifier.size(48.dp),
                                            ) {
                                                Icon(
                                                    com.lumina.ui.components.home.OmarchyHomeIcons.Download,
                                                    l10nDownloadFolder.fill(entry.name),
                                                    Modifier.size(LuminaIconSize.Medium),
                                                )
                                            }
                                        }
                                        Icon(
                                            if (entry.isDirectory) {
                                                com.lumina.ui.components.home.OmarchyHomeIcons.Forward
                                            } else {
                                                com.lumina.ui.components.home.OmarchyHomeIcons.Download
                                            },
                                            null,
                                            Modifier.size(LuminaIconSize.Small),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
            if (loading && listing != null) {
                LinearProgressIndicator(
                    Modifier.align(Alignment.TopCenter).fillMaxWidth().height(2.dp).semantics {
                        contentDescription = localizedLoadingRemoteFolder
                    },
                )
            }
        }
    }
}

@Composable
private fun formatRemoteFileSize(bytes: Long): String = when {
    bytes >= 1_000_000 -> stringResource(Res.string.msg_mb, bytes / 1_000_000)
    bytes >= 1_000 -> stringResource(Res.string.msg_kb, bytes / 1_000)
    bytes > 0 -> stringResource(Res.string.msg_bytes, bytes)
    else -> stringResource(Res.string.sui_empty_file)
}
