package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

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
    /** The host already uses this theme or workspace layout. */
    val current: Boolean = false,
)

/** The shipped palette an Omarchy theme entry would apply, for its swatch; null for other actions. */
internal fun PaletteEntry.themePreview(): com.lumina.ui.theme.OmarchyWebsiteTheme? =
    action?.takeIf { it.type == "theme" }?.target?.let { com.lumina.ui.theme.omarchyWebsiteTheme("omarchy:$it") }
        ?: action?.takeIf { it.type == "theme" }?.let { com.lumina.ui.theme.hostOmarchyTheme(title, null, null, null) }

internal enum class PaletteKind(val label: StringResource) {
    Window(Res.string.sui_palette_kind_window),
    Workspace(Res.string.sui_palette_kind_workspace),
    Action(Res.string.home_action),
    Shortcut(Res.string.companion_deck_shortcut),
    Keybind(Res.string.sui_palette_kind_keys),
}

/**
 * Lumina's own palette copy, already resolved for the current locale, so the entries
 * (and the search over them) can be built outside composition. Format strings carry
 * positional placeholders; [windowCounts] maps each workspace window count present in
 * the snapshot to its quantity string.
 */
internal data class PaletteCopy(
    val screenOffTitle: String,
    val screenOffDetail: String,
    val screenOnTitle: String,
    val screenOnDetail: String,
    val displaySize: String,
    val workspace: String,
    val workspaceNamed: String,
    val workspaceLayout: String,
    val defaultLayout: String,
    val modeLabels: Map<WorkspaceMode, String>,
    val valuePair: String,
    val emptyWorkspace: String,
    val windowCounts: Map<Int, String>,
    /** Readable key names for host bindings, from [rememberHyprlandKeyNames]. */
    val keyNames: Map<String, String>,
    val installItem: String,
    val defaultAgentItem: String,
)

@Composable
internal fun rememberPaletteCopy(snapshot: DesktopCompanionSnapshot): PaletteCopy {
    val counts = snapshot.workspaces.map { it.windows }.filter { it > 0 }.distinct()
    val windowCounts = counts.associateWith { pluralStringResource(Res.plurals.sui_palette_window_count, it, it) }
    val screenOffTitle = stringResource(Res.string.session_back_to_the_computer_s_screen)
    val screenOffDetail = stringResource(Res.string.sui_palette_screen_off_detail)
    val screenOnTitle = stringResource(Res.string.sui_palette_screen_on_title)
    val screenOnDetail = stringResource(Res.string.sui_palette_screen_on_detail)
    val displaySize = stringResource(Res.string.sui_display_size)
    val workspace = stringResource(Res.string.session_workspace)
    val workspaceNamed = stringResource(Res.string.sui_workspace_named)
    val workspaceLayout = stringResource(Res.string.desktop_workspace_layout)
    val defaultLayout = stringResource(Res.string.default_workspace_layout)
    val modeLabels = WorkspaceMode.entries.associateWith { stringResource(it.label) }
    val valuePair = stringResource(Res.string.sui_value_pair)
    val emptyWorkspace = stringResource(Res.string.session_empty)
    val keyNames = rememberHyprlandKeyNames()
    val installItem = stringResource(Res.string.menu_install_app)
    val defaultAgentItem = stringResource(Res.string.menu_default_agent_item)
    return remember(
        windowCounts, screenOffTitle, screenOffDetail, screenOnTitle, screenOnDetail, displaySize,
        workspace, workspaceNamed, workspaceLayout, defaultLayout, modeLabels, valuePair, emptyWorkspace,
        keyNames, installItem, defaultAgentItem,
    ) {
        PaletteCopy(
            screenOffTitle = screenOffTitle,
            screenOffDetail = screenOffDetail,
            screenOnTitle = screenOnTitle,
            screenOnDetail = screenOnDetail,
            displaySize = displaySize,
            workspace = workspace,
            workspaceNamed = workspaceNamed,
            workspaceLayout = workspaceLayout,
            defaultLayout = defaultLayout,
            modeLabels = modeLabels,
            valuePair = valuePair,
            emptyWorkspace = emptyWorkspace,
            windowCounts = windowCounts,
            keyNames = keyNames,
            installItem = installItem,
            defaultAgentItem = defaultAgentItem,
        )
    }
}

/** Everything the palette offers for [snapshot]: windows, workspaces, Omarchy menu actions, shortcuts.
 * The virtual-output entries ride the experimental `virtualDisplayLab` config flag (default off).
 * The `keywords` stay English on purpose: they are extra search aliases next to the translated titles. */
internal fun companionPaletteEntries(
    snapshot: DesktopCompanionSnapshot,
    displayTarget: String? = null,
    virtualDisplayLab: Boolean = false,
    copy: PaletteCopy,
): List<PaletteEntry> = buildList {
    fun workspaceLabel(id: Int, name: String?): String = if (name == null) copy.workspace.fill(id) else copy.workspaceNamed.fill(id, name)
    if (virtualDisplayLab) {
        if (snapshot.virtualDisplay != null) {
            add(
                PaletteEntry(
                    "screen:off",
                    PaletteKind.Action,
                    copy.screenOffTitle,
                    copy.screenOffDetail,
                    virtualDisplayOffAction(),
                    "display monitor",
                ),
            )
        } else if (displayTarget != null) {
            add(
                PaletteEntry(
                    "screen:on",
                    PaletteKind.Action,
                    copy.screenOnTitle,
                    copy.screenOnDetail.fill(
                        displayTarget.substringBefore('@').let { size ->
                            if ('x' in size) copy.displaySize.fill(size.substringBefore('x'), size.substringAfter('x')) else size
                        },
                    ),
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
                title = window.title.ifBlank { windowAppName(window.app) },
                detail = workspaceLabel(window.workspaceId, workspace).let { location ->
                    window.app.takeIf { it.isNotBlank() && it != window.title }?.let { copy.valuePair.fill(it, location) } ?: location
                },
                action = DesktopCompanionAction("focus_window", window.address),
                keywords = "${window.app} ${windowAppName(window.app)} ${window.workspaceId}",
            ),
        )
    }
    snapshot.workspaces.filter { it.id > 0 }.sortedBy { it.id }.forEach { workspace ->
        val name = workspace.name.takeIf { it.isNotBlank() && it != workspace.id.toString() }
        add(
            PaletteEntry(
                key = "workspace:${workspace.id}",
                kind = PaletteKind.Workspace,
                title = workspaceLabel(workspace.id, name),
                detail = if (workspace.windows <= 0) {
                    copy.emptyWorkspace
                } else {
                    copy.windowCounts[workspace.windows] ?: workspace.windows.toString()
                },
                action = DesktopCompanionAction("workspace", workspace.id.toString()),
                keywords = "go ${workspace.id}",
            ),
        )
    }
    val activeWorkspace = snapshot.workspaces.firstOrNull { it.active && it.id > 0 }
    if ("workspace_layout" in snapshot.capabilities && activeWorkspace != null) {
        WorkspaceMode.entries.forEach { mode ->
            val target = "${activeWorkspace.id}@${mode.id}"
            add(
                PaletteEntry(
                    key = "layout:$target",
                    kind = PaletteKind.Action,
                    title = copy.modeLabels.getValue(mode),
                    detail = copy.workspaceLayout.fill(activeWorkspace.id),
                    action = DesktopCompanionAction("workspace_layout", target),
                    keywords = if (mode ==
                        WorkspaceMode.Floating
                    ) {
                        "mouse mode traditional desktop floating windows"
                    } else {
                        "layout ${mode.id}"
                    },
                    current = mode.id == activeWorkspace.layout,
                ),
            )
        }
    }
    val menu = CompanionMenuIndex(snapshot.menu)
    val activeTheme = snapshot.theme?.let { com.lumina.ui.theme.hostOmarchyTheme(it.name, it.background, it.foreground, it.accent) }
    menu.actions.forEach { item ->
        val action = item.action ?: return@forEach
        val path = menu.breadcrumb(item.parentId, separator = " › ")
        add(
            PaletteEntry(
                key = "menu:${item.id}",
                kind = PaletteKind.Action,
                title = companionMenuActionLabel(item, copy.installItem, copy.defaultAgentItem),
                detail = when {
                    isTerminalAgentLaunch(action) -> item.description
                    action.type == "menu_action" && action.target.orEmpty().startsWith("appearance.workspace-layout.") -> copy.defaultLayout
                    else -> path.ifEmpty { item.description }
                },
                action = action,
                keywords = path,
                current = action.type == "theme" &&
                    activeTheme != null &&
                    (action.target == activeTheme.id || item.label.equals(activeTheme.name, ignoreCase = true)),
            ),
        )
    }
    // The host's own bindings, pressed as keys: the same thing the person's hands would do.
    snapshot.keybinds.distinct().forEach { bind ->
        val label = keybindLabel(bind, copy.keyNames)
        add(
            PaletteEntry(
                key = "keys:${bind.modifiers}:${bind.key}:${bind.description}",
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
 * Entries matching every word of [query], best first: exact title, title starts with the query, then a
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
        .sortedWith(
            compareBy<PaletteEntry> { entry ->
                val title = entry.title.lowercase()
                when {
                    title == needle -> 0
                    title.startsWith(needle) -> 1
                    title.split(Regex("[^a-z0-9]+")).any { it.startsWith(words.first()) } -> 2
                    needle in title -> 3
                    else -> 4
                }
            }.thenBy { companionMenuSearchPriority(it.action) },
        )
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
    val l10nMoveEnterRunEsc = stringResource(Res.string.session_move_enter_run_esc_close_ctrl)
    val l10nNothingMatches = stringResource(Res.string.session_nothing_matches)
    val l10nCanTBePressed = stringResource(Res.string.session_can_t_be_pressed_from_here)
    val operationUnavailableReason = localizedCompanionOperationUnavailableReason(snapshot.operation)
    val l10nNeedsScreenViewing = stringResource(Res.string.session_needs_screen_viewing)
    val localizedSearchWindowsWorkspacesAndActions = stringResource(Res.string.ui_search_windows_workspaces_and_actions_3c42f3)

    var query by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf<DesktopCompanionMenuItem?>(null) }
    val displayTarget = LocalClientDisplayTarget.current
    val virtualDisplayLab = LocalVirtualDisplayLab.current
    val copy = rememberPaletteCopy(snapshot)
    val entries = remember(snapshot, displayTarget, virtualDisplayLab, copy) {
        companionPaletteEntries(snapshot, displayTarget, virtualDisplayLab, copy)
    }
    val results = remember(entries, query) { filterPalette(entries, query) }
    var selectedKey by remember(query) { mutableStateOf<String?>(null) }
    val selected = results.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
    val list = rememberLazyListState()
    LaunchedEffect(query, selected) { if (results.isNotEmpty()) list.scrollToItem(selected) }
    fun runnable(entry: PaletteEntry) = enabled &&
        !(entry.current && entry.action?.type == "workspace_layout") &&
        (
            entry.action?.let { !companionOperationBlocksAction(it, snapshot.operation) } ?: (entry.chord != null && onChord != null)
            )
    fun run(entry: PaletteEntry) {
        if (!runnable(entry)) return
        val menuItem = snapshot.menu.firstOrNull { entry.key == "menu:${it.id}" }
        if (menuItem != null && isDestructiveMenuItem(menuItem)) {
            confirmation = menuItem
            return
        }
        onDismiss()
        entry.action?.let { onInvoke(it.scopedTo(snapshot)) } ?: entry.chord?.let { onChord?.invoke(it) }
    }
    com.lumina.ui.components.LuminaPaletteFrame(
        onDismiss = onDismiss,
        footer = l10nMoveEnterRunEsc,
        onSearchKey = { event ->
            if (event.type != KeyEventType.KeyDown) return@LuminaPaletteFrame false
            when (event.key) {
                Key.DirectionDown -> {
                    if (results.isNotEmpty()) selectedKey = results[(selected + 1).coerceAtMost(results.lastIndex)].key
                    true
                }
                Key.DirectionUp -> {
                    selectedKey = results.getOrNull((selected - 1).coerceAtLeast(0))?.key
                    true
                }
                Key.Enter, Key.NumPadEnter -> {
                    results.getOrNull(selected)?.let(::run)
                    true
                }
                else -> false
            }
        },
        searchField = { fieldModifier ->
            LuminaSearchField(
                query = query,
                onQueryChange = { query = it },
                label = localizedSearchWindowsWorkspacesAndActions,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                fieldModifier = fieldModifier,
                colors = com.lumina.ui.components.bareSearchFieldColors(),
                openKeyboard = true,
                onSubmit = { results.getOrNull(selected)?.let(::run) },
            )
        },
    ) {
        if (results.isEmpty()) {
            Text(
                l10nNothingMatches.fill(query.take(60)),
                Modifier.padding(20.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            LazyColumn(Modifier.heightIn(max = 420.dp), state = list) {
                itemsIndexed(results, key = { _, entry -> entry.key }) { index, entry ->
                    val note = when {
                        entry.action?.let { companionOperationBlocksAction(it, snapshot.operation) } == true -> operationUnavailableReason
                        entry.kind != PaletteKind.Keybind -> null
                        entry.chord == null -> l10nCanTBePressed
                        onChord == null -> l10nNeedsScreenViewing
                        else -> null
                    }
                    PaletteRow(entry, index == selected, runnable(entry), note, query) { run(entry) }
                }
            }
        }
    }
    confirmation?.let { item ->
        CompanionMenuActionConfirmation(
            item = item,
            snapshot = snapshot,
            enabled = enabled,
            onInvoke = {
                onDismiss()
                onInvoke(it.scopedTo(snapshot))
            },
            onDismiss = { confirmation = null },
        )
    }
}

@Composable
private fun PaletteRow(entry: PaletteEntry, selected: Boolean, enabled: Boolean, note: String?, query: String, onClick: () -> Unit) {
    val l10nCurrent = stringResource(Res.string.home_current)
    val colors = MaterialTheme.colorScheme
    com.lumina.ui.components.LuminaPaletteRow(
        title = entry.title,
        highlight = query,
        detail = entry.detail,
        trailing = note ?: if (entry.current) l10nCurrent else stringResource(entry.kind.label),
        trailingAccent = entry.current && note == null,
        selected = selected,
        enabled = enabled,
        onClick = onClick,
    ) {
        val swatch = remember(entry) { entry.themePreview() }
        if (swatch != null) {
            com.lumina.ui.components.home.ThemeSwatch(swatch.background, swatch.foreground, swatch.accent)
        } else {
            Icon(
                if (entry.kind == PaletteKind.Window) windowAppIcon(entry.keywords) else entry.kind.icon(),
                null,
                Modifier.size(LuminaIconSize.Small),
                tint = if (selected) colors.primary else colors.onSurfaceVariant,
            )
        }
    }
}
