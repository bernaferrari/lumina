package com.luminaflex.ui.components.session

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.*

/** One list of real windows; workspace changes and window moves are separate actions. */
@Composable
internal fun CompanionDesktopPage(snapshot: DesktopCompanionSnapshot, enabled: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var searching by rememberSaveable { mutableStateOf(false) }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var layout by rememberSaveable { mutableStateOf(false) }
    var workspaceMenu by remember { mutableStateOf(false) }
    val active = snapshot.workspaces.firstOrNull { it.active }
    val windows = companionVisibleWindows(snapshot, query, showAll).distinctBy { it.address }
    val colors = MaterialTheme.colorScheme

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Windows", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = { searching = !searching; if (!searching) query = "" }) {
                Icon(if (searching) Icons.Rounded.Close else Icons.Rounded.Search, if (searching) "Close window search" else "Search windows")
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                TextButton(onClick = { workspaceMenu = true }) {
                    Text(if (showAll || active == null) "All workspaces" else workspaceLabel(active))
                    Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
                }
                DropdownMenu(expanded = workspaceMenu, onDismissRequest = { workspaceMenu = false }) {
                    DropdownMenuItem(text = { Text("All workspaces") }, onClick = { showAll = true; layout = false; workspaceMenu = false })
                    snapshot.workspaces.distinctBy { it.id }.forEach { workspace ->
                        DropdownMenuItem(text = { Text(workspaceLabel(workspace)) }, enabled = enabled || workspace.active,
                            onClick = {
                                workspaceMenu = false; showAll = false
                                if (!workspace.active && enabled) invoke(DesktopCompanionAction("workspace", workspace.id.toString()))
                            })
                    }
                }
            }
            if (!showAll && query.isBlank() && windows.isNotEmpty()) TextButton(onClick = { layout = !layout }) {
                Icon(if (layout) Icons.Rounded.ViewList else Icons.Rounded.Dashboard, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (layout) "List" else "Layout")
            }
        }
        if (searching) OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            label = { Text("Search all windows") }, leadingIcon = { Icon(Icons.Rounded.Search, null) },
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp),
        )
        if (layout && query.isBlank() && !showAll) {
            CompanionWindowOverview(snapshot, enabled, invoke)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                windows.forEach { window ->
                    key(window.address) { DesktopWindowRow(window, snapshot, enabled, showAll || query.isNotBlank(), invoke) }
                }
            }
            if (windows.isEmpty()) Text(
                if (query.isNotBlank()) "No windows match “${query.trim()}”." else "No open windows here.",
                modifier = Modifier.padding(vertical = 24.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
            )
        }
    }
}

private fun workspaceLabel(workspace: DesktopCompanionWorkspace): String =
    if (workspace.name.isBlank() || workspace.name == workspace.id.toString()) "Workspace ${workspace.id}" else "${workspace.id} · ${workspace.name}"

@Composable
private fun DesktopWindowRow(window: DesktopCompanionWindow, snapshot: DesktopCompanionSnapshot, enabled: Boolean, showWorkspace: Boolean, invoke: (DesktopCompanionAction) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    val icon = remember(window.icon) { window.icon?.let { decodeCompanionIcon(it.dataBase64, it.mimeType, it.width, it.height) } }
    val destinations = snapshot.workspaces.filter { it.id > 0 && it.id != window.workspaceId }.distinctBy { it.id }
    val canMove = "move_window_to_workspace" in snapshot.capabilities && destinations.isNotEmpty()
    Surface(
        onClick = { invoke(DesktopCompanionAction("focus_window", window.address)) }, enabled = enabled,
        color = if (window.focused) colors.primary.copy(alpha = 0.09f) else colors.surface,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().semantics { stateDescription = if (window.focused) "Focused window" else "Tap to focus window" },
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 88.dp).padding(start = 14.dp, top = 14.dp, bottom = 14.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = RoundedCornerShape(10.dp), color = colors.onSurface.copy(alpha = 0.05f)) {
                Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
                    if (icon != null) Image(icon, null, Modifier.size(30.dp))
                    else Icon(Icons.Rounded.DesktopWindows, null, Modifier.size(24.dp), tint = colors.onSurfaceVariant)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(window.app.ifBlank { "Application" }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (window.title.isNotBlank() && window.title != window.app) Text(window.title, style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (showWorkspace) Text("Workspace ${window.workspaceId}", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
            if (window.focused) Icon(Icons.Rounded.Check, "Active window", Modifier.size(16.dp), tint = colors.primary)
            if (canMove) Box {
                IconButton(onClick = { menu = true }, enabled = enabled) { Icon(Icons.Rounded.MoreHoriz, "Actions for ${window.app}") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    destinations.forEach { destination ->
                        DropdownMenuItem(text = { Text("Move to ${workspaceLabel(destination).replaceFirstChar { it.lowercase() }}") }, onClick = {
                            menu = false
                            companionMoveAction(snapshot, enabled, window.address, destination.id)?.let(invoke)
                        })
                    }
                }
            } else Spacer(Modifier.width(8.dp))
        }
    }
}
