package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.CompanionFavorite
import com.luminaflex.domain.model.CompanionFavoriteSource
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionMenuItem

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
) {
    var folderId by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmation by remember { mutableStateOf<DesktopCompanionMenuItem?>(null) }
    val menu = remember(items) { CompanionMenuIndex(items) }
    // Host refresh may remove a folder. Fall back to the root without retaining stale actions.
    val folder = folderId?.let(menu::folder)
    val currentId = folder?.id
    val visible = menu.visibleItems(currentId, query)

    Row(verticalAlignment = Alignment.CenterVertically) {
        if (folder != null) {
            IconButton(onClick = {
                folderId = folder.parentId
                query = ""
            }) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back to ${menu.folder(folder.parentId)?.label ?: "menu"}")
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(folder?.label ?: "Menu", style = MaterialTheme.typography.titleMedium)
            if (folder != null) {
                Text(
                    menu.breadcrumb(currentId),
                    style = MaterialTheme.typography.bodySmall,
                    color = foreground.copy(alpha = 0.72f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
    Column(Modifier.fillMaxWidth().border(BorderStroke(1.dp, foreground.copy(alpha = 0.6f)), RectangleShape)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Go to an app or action") },
            shape = RectangleShape,
            singleLine = true,
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Search menu" },
            leadingIcon = { Text(">", color = accent) },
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
            )
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            visible.forEach { item ->
                val isFolder = menu.isFolder(item)
                val canInvoke = isFolder || (actionsEnabled && item.action != null)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 56.dp)
                        .combinedClickable(
                            enabled = canInvoke,
                            role = Role.Button,
                            onClick = {
                                if (isFolder) {
                                    folderId = item.id
                                    query = ""
                                } else if (actionsEnabled) {
                                    item.action?.let(onInvokeAction)
                                }
                            },
                            onLongClick = if (!isFolder && item.action != null) {
                                { onToggleFavorite(CompanionFavorite(CompanionFavoriteSource.MENU, item.id, item.label)) }
                            } else null,
                        )
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        companionMenuIcon(item, isFolder),
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.padding(end = 14.dp).size(18.dp),
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.label, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val detail = if (query.isNotBlank()) menu.breadcrumb(item.parentId) else item.description
                        if (!detail.isNullOrBlank()) {
                            Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (isFolder) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = "Open ${item.label}", tint = accent)
                }
                if (item != visible.last()) {
                    androidx.compose.material3.HorizontalDivider(color = foreground.copy(alpha = 0.12f))
                }
            }
        }
    }
}

private fun companionMenuIcon(item: DesktopCompanionMenuItem, isFolder: Boolean) = when {
    isFolder -> when {
        item.id.contains("app", ignoreCase = true) -> Icons.Rounded.Apps
        item.id.contains("style", ignoreCase = true) || item.id.contains("theme", ignoreCase = true) -> Icons.Rounded.Palette
        item.id.contains("setup", ignoreCase = true) || item.id.contains("system", ignoreCase = true) -> Icons.Rounded.Settings
        else -> Icons.Rounded.FolderOpen
    }
    item.id.contains("install", ignoreCase = true) || item.id.contains("download", ignoreCase = true) -> Icons.Rounded.Download
    item.id.contains("update", ignoreCase = true) -> Icons.Rounded.SystemUpdate
    item.id.contains("about", ignoreCase = true) -> Icons.Rounded.Info
    else -> Icons.Rounded.Bolt
}

/** Bound and validate the hierarchy before using host IDs as Compose list keys. */
internal class CompanionMenuIndex(items: List<DesktopCompanionMenuItem>) {
    private val unique = items.take(256).filter { it.id.isNotBlank() && it.label.isNotBlank() }.distinctBy { it.id }.associateBy { it.id }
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
            valid.filter {
                it.label.contains(search, ignoreCase = true) ||
                    it.description.orEmpty().contains(search, ignoreCase = true) ||
                    breadcrumb(it.parentId).contains(search, ignoreCase = true)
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
