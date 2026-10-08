package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.home.OmarchyHomeIcons

/** One thing the palette can do on the remote desktop. */
internal data class PaletteEntry(
    val key: String,
    val kind: PaletteKind,
    val title: String,
    val detail: String?,
    /** A semantic host action, or null for a key binding pressed through [chord]. */
    val action: DesktopCompanionAction?,
    /** Extra words that should match, such as the app class or a workspace number. */
    val keywords: String = "",
    val chord: List<com.lumina.engine.sunshine.SunshineInputEvent>? = null,
    /** The host's active Omarchy theme, for a theme entry. */
    val current: Boolean = false,
)

/** The shipped palette an Omarchy theme entry would apply, for its swatch; null for other actions. */
internal fun PaletteEntry.themePreview(): com.lumina.ui.theme.OmarchyWebsiteTheme? =
    action?.takeIf { it.type == "theme" }?.target?.let { com.lumina.ui.theme.omarchyWebsiteTheme("omarchy:$it") }
        ?: action?.takeIf { it.type == "theme" }?.let { com.lumina.ui.theme.hostOmarchyTheme(title, null, null, null) }

internal enum class PaletteKind(val label: String) {
    Window(
        "Window",
    ),
    Workspace("Workspace"),
    Action("Action"),
    Shortcut("Shortcut"),
    Keybind("Keys"),
}

/** Everything the palette offers for [snapshot]: windows, workspaces, Omarchy menu actions, shortcuts.
 * The virtual-output entries ride the experimental `virtualDisplayLab` config flag (default off). */
internal fun companionPaletteEntries(
    snapshot: DesktopCompanionSnapshot,
    displayTarget: String? = null,
    virtualDisplayLab: Boolean = false,
): List<PaletteEntry> = buildList {
    if (virtualDisplayLab) {
        if (snapshot.virtualDisplay != null) {
            add(
                PaletteEntry(
                    "screen:off",
                    PaletteKind.Action,
                    "Back to the computer’s screen",
                    "Remove the screen made for this device",
                    virtualDisplayOffAction(),
                    "display monitor",
                ),
            )
        } else if (displayTarget != null) {
            add(
                PaletteEntry(
                    "screen:on",
                    PaletteKind.Action,
                    "Make a screen for this device",
                    "A ${displayTarget.substringBefore('@').replace("x", " × ")} screen on the computer",
                    virtualDisplayAction(displayTarget),
                    "display monitor fit",
                ),
            )
        }
    }
    val workspaceNames = snapshot.workspaces.associate { it.id to it.name }
    snapshot.windows.distinctBy { it.address }.forEach { window ->
        val workspace = workspaceNames[window.workspaceId]?.takeIf { it.isNotBlank() && it != window.workspaceId.toString() }
        add(
            PaletteEntry(
                key = "window:${window.address}",
                kind = PaletteKind.Window,
                title = window.title.ifBlank { window.app },
                detail = listOfNotNull(
                    window.app.takeIf { it.isNotBlank() && it != window.title },
                    "Workspace ${window.workspaceId}" + (workspace?.let { " · $it" } ?: ""),
                )
                    .joinToString(" · "),
                action = DesktopCompanionAction("focus_window", window.address),
                keywords = "${window.app} ${window.workspaceId}",
            ),
        )
    }
    snapshot.workspaces.filter { it.id > 0 }.sortedBy { it.id }.forEach { workspace ->
        val name = workspace.name.takeIf { it.isNotBlank() && it != workspace.id.toString() }
        add(
            PaletteEntry(
                key = "workspace:${workspace.id}",
                kind = PaletteKind.Workspace,
                title = "Workspace ${workspace.id}" + (name?.let { " · $it" } ?: ""),
                detail = when (workspace.windows) {
                    0 -> "Empty"
                    1 -> "1 window"
                    else -> "${workspace.windows} windows"
                },
                action = DesktopCompanionAction("workspace", workspace.id.toString()),
                keywords = "go ${workspace.id}",
            ),
        )
    }
    val menuById = snapshot.menu.associateBy { it.id }
    val activeTheme = snapshot.theme?.let { com.lumina.ui.theme.hostOmarchyTheme(it.name, it.background, it.foreground, it.accent) }
    snapshot.menu.forEach { item ->
        val action = item.action ?: return@forEach
        val path = generateSequence(item.parentId?.let(menuById::get)) { it.parentId?.let(menuById::get) }
            .map { it.label }.toList().asReversed()
        add(
            PaletteEntry(
                key = "menu:${item.id}",
                kind = PaletteKind.Action,
                title = item.label,
                detail = (path.takeIf { it.isNotEmpty() }?.joinToString(" › ") ?: item.description),
                action = action,
                keywords = path.joinToString(" "),
                current = action.type == "theme" &&
                    activeTheme != null &&
                    (action.target == activeTheme.id || item.label.equals(activeTheme.name, ignoreCase = true)),
            ),
        )
    }
    // The host's own bindings, pressed as keys: the same thing the person's hands would do.
    snapshot.keybinds.forEach { bind ->
        val label = keybindLabel(bind)
        add(
            PaletteEntry(
                key = "keys:$label",
                kind = PaletteKind.Keybind,
                title = bind.description.replaceFirstChar(Char::uppercase),
                detail = label,
                action = null,
                keywords = "keys ${bind.modifiers.joinToString(" ")} ${bind.key}",
                chord = keybindChord(bind),
            ),
        )
    }
    snapshot.shortcuts.forEach { shortcut ->
        add(
            PaletteEntry(
                key = "shortcut:${shortcut.id}",
                kind = PaletteKind.Shortcut,
                title = shortcut.label,
                detail = shortcut.shortcut.takeIf { it.isNotBlank() },
                action = DesktopCompanionAction("shortcut", shortcut.id),
            ),
        )
    }
}

/**
 * Entries matching every word of [query], best first: title starts with the query, then a
 * word in the title starts with it, then anywhere. An empty query lists windows first.
 */
internal fun filterPalette(entries: List<PaletteEntry>, query: String): List<PaletteEntry> {
    val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (words.isEmpty()) return entries
    val needle = words.joinToString(" ")
    return entries
        .filter { entry ->
            val haystack = "${entry.title} ${entry.detail.orEmpty()} ${entry.keywords}".lowercase()
            words.all { it in haystack }
        }
        .sortedBy { entry ->
            val title = entry.title.lowercase()
            when {
                title.startsWith(needle) -> 0
                title.split(Regex("[^a-z0-9]+")).any { it.startsWith(words.first()) } -> 1
                needle in title -> 2
                else -> 3
            }
        }
}

private fun PaletteKind.icon(): ImageVector = when (this) {
    PaletteKind.Window -> OmarchyHomeIcons.Square
    PaletteKind.Workspace -> OmarchyHomeIcons.Grid
    PaletteKind.Action -> OmarchyHomeIcons.Bolt
    PaletteKind.Shortcut -> OmarchyHomeIcons.Keyboard
    PaletteKind.Keybind -> OmarchyHomeIcons.Command
}

/**
 * A launcher for the remote desktop, in the spirit of Omarchy's own: type to find a window,
 * workspace, menu action or shortcut; arrows move; Enter runs it. Nothing runs while typing.
 */
@Composable
internal fun CompanionCommandPalette(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    onInvoke: (DesktopCompanionAction) -> Unit,
    onDismiss: () -> Unit,
    /** Presses key bindings on the remote; null while there's no live input to send them through. */
    onChord: ((List<com.lumina.engine.sunshine.SunshineInputEvent>) -> Unit)? = null,
) {
    var query by remember { mutableStateOf("") }
    val displayTarget = LocalClientDisplayTarget.current
    val virtualDisplayLab = LocalVirtualDisplayLab.current
    val entries = remember(snapshot, displayTarget, virtualDisplayLab) {
        companionPaletteEntries(snapshot, displayTarget, virtualDisplayLab)
    }
    val results = remember(entries, query) { filterPalette(entries, query) }
    var selected by remember { mutableIntStateOf(0) }
    LaunchedEffect(query) { selected = 0 }
    val list = rememberLazyListState()
    LaunchedEffect(selected) { if (results.isNotEmpty()) list.animateScrollToItem(selected.coerceIn(0, results.lastIndex)) }
    fun runnable(entry: PaletteEntry) = enabled && (entry.action != null || (entry.chord != null && onChord != null))
    fun run(entry: PaletteEntry) {
        if (!runnable(entry)) return
        onDismiss()
        entry.action?.let { onInvoke(it.scopedTo(snapshot)) } ?: entry.chord?.let { onChord?.invoke(it) }
    }
    Dialog(onDismissRequest = onDismiss, properties = remember { DialogProperties(usePlatformDefaultWidth = false) }) {
        Box(
            Modifier.fillMaxSize().clickable(interactionSource = null, indication = null, onClick = onDismiss),
            contentAlignment = Alignment.TopCenter,
        ) {
            Surface(
                Modifier.padding(top = 72.dp, start = 16.dp, end = 16.dp).widthIn(max = 620.dp).fillMaxWidth()
                    .clickable(interactionSource = null, indication = null) { }
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (event.key) {
                            Key.DirectionDown -> {
                                if (results.isNotEmpty()) selected = (selected + 1).coerceAtMost(results.lastIndex)
                                true
                            }
                            Key.DirectionUp -> {
                                selected = (selected - 1).coerceAtLeast(0)
                                true
                            }
                            Key.Enter, Key.NumPadEnter -> {
                                results.getOrNull(selected)?.let(::run)
                                true
                            }
                            Key.Escape -> {
                                onDismiss()
                                true
                            }
                            else -> false
                        }
                    },
                shape = RoundedCornerShape(4.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
            ) {
                Column {
                    LuminaSearchField(
                        query = query,
                        onQueryChange = { query = it },
                        label = "Search windows, workspaces and actions",
                        placeholder = "Go to…",
                        modifier = Modifier.padding(12.dp),
                        autoFocus = true,
                        onSubmit = { results.getOrNull(selected)?.let(::run) },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    if (results.isEmpty()) {
                        Text(
                            "Nothing matches “${query.take(60)}”.",
                            Modifier.padding(20.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        LazyColumn(Modifier.heightIn(max = 420.dp), state = list) {
                            itemsIndexed(results, key = { _, entry -> entry.key }) { index, entry ->
                                val note = when {
                                    entry.kind != PaletteKind.Keybind -> null
                                    entry.chord == null -> "Can’t be pressed from here"
                                    onChord == null -> "Needs screen viewing"
                                    else -> null
                                }
                                PaletteRow(entry, index == selected, runnable(entry), note) { run(entry) }
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                    Text(
                        "↑↓ move · Enter run · Esc close · Ctrl+Alt+1–9 workspaces · Ctrl+Alt+W windows",
                        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, letterSpacing = 0.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun PaletteRow(entry: PaletteEntry, selected: Boolean, enabled: Boolean, note: String?, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .background(if (selected) colors.primary.copy(alpha = 0.14f) else colors.surfaceContainerLow)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val swatch = remember(entry) { entry.themePreview() }
        if (swatch != null) {
            // A theme shows its own colors: the page, with its accent along the bottom.
            Box(
                Modifier.size(16.dp).background(swatch.background, RoundedCornerShape(2.dp))
                    .border(Dp.Hairline, swatch.foreground.copy(alpha = 0.35f), RoundedCornerShape(2.dp)),
                contentAlignment = Alignment.BottomCenter,
            ) {
                Box(Modifier.fillMaxWidth().height(5.dp).padding(horizontal = 3.dp).padding(bottom = 3.dp).background(swatch.accent))
            }
        } else {
            Icon(
                if (entry.kind == PaletteKind.Window) windowAppIcon(entry.keywords) else entry.kind.icon(),
                null,
                Modifier.size(16.dp),
                tint = if (selected) colors.primary else colors.onSurfaceVariant,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                entry.title,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp),
                color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.5f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            entry.detail?.let {
                Text(
                    it,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            note ?: if (entry.current) "Current" else entry.kind.label,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
            color = if (entry.current && note == null) colors.primary else colors.onSurfaceVariant,
        )
    }
}
