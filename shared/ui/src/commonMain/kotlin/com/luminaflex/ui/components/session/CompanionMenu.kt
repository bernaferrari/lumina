package com.luminaflex.ui.components.session

import androidx.compose.foundation.border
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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.CompanionFavorite
import com.luminaflex.domain.model.CompanionFavoriteSource
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionMenuItem

/** Local navigation over host metadata; only a leaf selection crosses the network. */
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
            Text(folder?.label ?: "Omarchy menu", style = MaterialTheme.typography.titleMedium)
            Text(
                if (query.isNotBlank()) "Searching all menu items" else menu.breadcrumb(currentId).ifBlank { "Select a command" },
                style = MaterialTheme.typography.bodySmall,
                color = foreground,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    Column(Modifier.fillMaxWidth().border(1.dp, foreground.copy(alpha = 0.6f), RectangleShape).padding(8.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search menu") },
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
                Card(
                    onClick = {
                        if (isFolder) {
                            folderId = item.id
                            query = ""
                        } else if (actionsEnabled) {
                            item.action?.let(onInvokeAction)
                        }
                    },
                    enabled = isFolder || (actionsEnabled && item.action != null),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    shape = RectangleShape,

                    colors = CardDefaults.cardColors(
                        containerColor = Color.Transparent,
                        contentColor = foreground,
                        disabledContainerColor = foreground.copy(alpha = 0.04f),
                        disabledContentColor = foreground,
                    ),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (isFolder) Icons.Rounded.FolderOpen else Icons.Rounded.Bolt,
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
                        if (!isFolder && item.action != null) {
                            FavoriteToggle(
                                CompanionFavorite(CompanionFavoriteSource.MENU, item.id, item.label),
                                favorites,
                                onToggleFavorite,
                            )
                        }
                        if (isFolder) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, contentDescription = null, tint = accent)
                    }
                }
            }
        }
    }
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
