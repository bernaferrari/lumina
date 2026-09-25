package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.CompanionFavoriteSource
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionOperation
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.LuminaBackHandler

/** Local navigation over host metadata; only a leaf selection crosses the network. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CompanionMenu(
    items: List<DesktopCompanionMenuItem>,
    actionsEnabled: Boolean,
    foreground: Color,
    accent: Color,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    favorites: List<CompanionFavorite> = emptyList(),
    onToggleFavorite: (CompanionFavorite) -> Unit = {},
    operation: DesktopCompanionOperation? = null,
    onDismiss: () -> Unit,
) {
    var folderId by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmation by remember { mutableStateOf<DesktopCompanionMenuItem?>(null) }
    val menu = remember(items) { CompanionMenuIndex(items) }
    // Host refresh may remove a folder. Fall back to the root without retaining stale actions.
    val folder = folderId?.let(menu::folder)
    val currentId = folder?.id
    val visible = menu.visibleItems(currentId, query)

    val navigateBack: () -> Unit = {
        if (query.isNotEmpty()) {
            query = ""
        } else if (folder != null) {
            folderId = folder.parentId
        } else {
            onDismiss()
        }
    }
    LuminaBackHandler(onBack = navigateBack)
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = navigateBack) {
                Icon(
                    Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = when {
                        query.isNotEmpty() -> "Clear menu search"
                        folder ==
                            null -> "Back to remote"
                        else -> "Back to ${menu.folder(folder.parentId)?.label ?: "menu"}"
                    },
                )
            }
            Text(
                folder?.label ?: "Menu",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            OmarchyTextButton(onClick = onDismiss) { Text("Done") }
        }
        Column(
            Modifier.weight(
                1f,
            ).padding(horizontal = 16.dp, vertical = 8.dp).border(BorderStroke(1.dp, foreground.copy(alpha = 0.35f)), RectangleShape),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text(if (folder == null) "Go…" else "Search ${folder.label.lowercase()}…") },
                shape = RectangleShape,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = MaterialTheme.typography.bodyMedium.fontFamily),
                modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search menu" },
                trailingIcon = if (query.isNotEmpty()) {
                    { IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, contentDescription = "Clear menu search") } }
                } else {
                    null
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = foreground,
                    unfocusedTextColor = foreground,
                    focusedLabelColor = accent,
                    unfocusedLabelColor = foreground,
                    focusedBorderColor = accent,
                    unfocusedBorderColor = Color.Transparent,
                    cursorColor = accent,
                ),
            )
            if (visible.isEmpty()) {
                Text(
                    if (query.isNotBlank()) "No menu items match “${query.take(80)}”." else "This host has no menu items available here.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                state = remember(currentId, query) { LazyListState() },
            ) {
                items(visible, key = { it.id }) { item ->
                    val isFolder = menu.isFolder(item)
                    val operationBlocked = item.action?.let { companionOperationBlocksAction(it, operation) } == true
                    val canInvoke = isFolder || (actionsEnabled && item.action != null && !operationBlocked)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .combinedClickable(
                                enabled = canInvoke,
                                role = Role.Button,
                                onClick = {
                                    if (isFolder) {
                                        folderId = item.id
                                        query = ""
                                    } else if (actionsEnabled && !operationBlocked) {
                                        if (isDestructiveMenuItem(item)) {
                                            confirmation = item
                                        } else {
                                            item.action?.let(onInvokeAction)
                                        }
                                    }
                                },
                                onLongClick = if (!isFolder && item.action != null) {
                                    { onToggleFavorite(CompanionFavorite(CompanionFavoriteSource.MENU, item.id, item.label)) }
                                } else {
                                    null
                                },
                            )
                            .semantics {
                                if (operationBlocked) {
                                    stateDescription = companionOperationUnavailableReason(operation)
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val bitmap =
                            remember(item.icon) { item.icon?.let { decodeCompanionIcon(it.dataBase64, it.mimeType, it.width, it.height) } }
                        Box(Modifier.padding(end = 14.dp).size(22.dp), contentAlignment = Alignment.Center) {
                            if (bitmap != null) {
                                Image(
                                    bitmap,
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    colorFilter = if (item.icon?.kind == "menu_glyph") {
                                        androidx.compose.ui.graphics.ColorFilter.tint(MaterialTheme.colorScheme.onSurface)
                                    } else {
                                        null
                                    },
                                )
                            } else {
                                Icon(
                                    if (isFolder) Icons.Rounded.FolderOpen else Icons.Rounded.Apps,
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                item.label,
                                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = MaterialTheme.typography.bodyMedium.fontFamily),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val detail = if (query.isNotBlank()) menu.breadcrumb(item.parentId) else item.description
                            if (!detail.isNullOrBlank()) {
                                Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (isFolder) {
                            Icon(
                                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                                contentDescription = "Open ${item.label}",
                                tint = accent,
                            )
                        }
                    }
                }
            }
        }
    }
    confirmation?.let { item ->
        OmarchyAlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text("Confirm ${item.label}") },
            text = { Text("This action will run on your computer and may close sessions or change system files.") },
            confirmButton = {
                OmarchyTextButton(onClick = {
                    confirmation = null
                    item.action?.let(onInvokeAction)
                }) { Text("Continue") }
            },
            dismissButton = {
                OmarchyTextButton(onClick = { confirmation = null }) { Text("Cancel") }
            },
        )
    }
}

internal fun isDestructiveMenuItem(item: DesktopCompanionMenuItem): Boolean {
    val values = listOf(
        item.id.lowercase(),
        item.action?.type?.lowercase().orEmpty(),
        item.action?.target?.lowercase().orEmpty(),
    )
    return values.any { value ->
        value == "system.shutdown" ||
            value == "system.reboot" ||
            value == "system.logout" ||
            value == "system.suspend" ||
            value == "system.hibernate" ||
            value.startsWith("remove.") ||
            value.startsWith("update.config.")
    }
}

/** Bound and validate the hierarchy before using host IDs as Compose list keys. */
internal class CompanionMenuIndex(items: List<DesktopCompanionMenuItem>) {
    private val unique = items.take(1024).filter { it.id.isNotBlank() && it.label.isNotBlank() }.distinctBy { it.id }.associateBy { it.id }
    private val valid = unique.values.filter { item ->
        val seen = mutableSetOf(item.id)
        var parent = item.parentId
        var depth = 0
        var allowed = true
        while (parent != null) {
            val node = unique[parent]
            if (node == null || !seen.add(parent) || ++depth > 12) {
                allowed = false
                break
            }
            parent = node.parentId
        }
        allowed
    }
    private val byId = valid.associateBy { it.id }

    fun action(id: String): DesktopCompanionAction? = byId[id]?.takeUnless(::isFolder)?.action

    fun isFolder(item: DesktopCompanionMenuItem): Boolean = item.action == null || valid.any { it.parentId == item.id }
    fun folder(id: String?): DesktopCompanionMenuItem? = byId[id]?.takeIf(::isFolder)
    fun visibleItems(parentId: String?, query: String): List<DesktopCompanionMenuItem> {
        val search = query.trim()
        return if (search.isEmpty()) {
            valid.filter { it.parentId == parentId }
        } else {
            valid.filter { item ->
                val inSection = parentId == null || generateSequence(item.parentId) { byId[it]?.parentId }.any { it == parentId }
                inSection &&
                    (
                        item.label.contains(search, ignoreCase = true) ||
                            item.description.orEmpty().contains(search, ignoreCase = true) ||
                            breadcrumb(item.parentId).contains(search, ignoreCase = true)
                        )
            }
        }
    }
    fun breadcrumb(id: String?): String {
        val labels = mutableListOf<String>()
        var cursor = id
        repeat(13) {
            val item = byId[cursor] ?: return labels.reversed().joinToString(" / ")
            labels += item.label
            cursor = item.parentId
        }
        return labels.reversed().joinToString(" / ")
    }
}
