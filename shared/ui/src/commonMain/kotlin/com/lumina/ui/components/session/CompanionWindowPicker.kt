package com.lumina.ui.components.session

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.protocol.*
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

internal class WindowPickerState {
    var query by mutableStateOf("")
    var order by mutableStateOf(emptyList<String>())
    val list = LazyListState()
}

/** One virtualized, title-first view works as a phone picker or a desktop sidebar. */
@Composable
internal fun CompanionWindowPicker(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    onClose: () -> Unit,
    onFocused: () -> Unit = {},
    onArrange: () -> Unit = {},
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    state: WindowPickerState = remember(snapshot.generation) {
        WindowPickerState()
    },
    selection: SessionSelectionCoordinator = rememberSessionSelection(),
    pinned: Boolean = false,
    onPinToggle: (() -> Unit)? = null,
) {
    val fineWindowGone = stringResource(Res.string.fine_window_gone)
    val fineControlsUnavailable = stringResource(Res.string.fine_controls_unavailable)
    val fineUnconfirmed = stringResource(Res.string.fine_unconfirmed)
    val fineWindows = stringResource(Res.string.fine_windows)
    val fineCloseWindows = stringResource(Res.string.fine_close_windows)
    val fineFindWindow = stringResource(Res.string.fine_find_window)
    val fineNoWindows = stringResource(Res.string.fine_no_windows)
    val fineNoMatches = stringResource(Res.string.fine_no_matches)
    val fineWorkspaceEmpty = stringResource(Res.string.fine_workspace_empty)
    val fineArrange = stringResource(Res.string.fine_arrange)
    var query by state::query
    var order by state::order
    val currentOrder = stableWindowOrder(order, snapshot.windows)
    SideEffect { if (order != currentOrder) order = currentOrder }
    val groups = windowPickerGroups(snapshot, currentOrder, query)
    val candidates = groups.flatMap { it.windows }
    var highlighted by remember(snapshot.generation) { mutableStateOf<String?>(null) }
    val pending = selection.requested
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestInvoke by rememberUpdatedState(invoke)
    val latestFocused by rememberUpdatedState(onFocused)
    val list = state.list
    val scope = rememberCoroutineScope()
    fun select(address: String) {
        val action = windowFocusAction(latestSnapshot, address, latestEnabled) ?: return
        if (pending == address) return
        if (latestSnapshot.windows.any { it.address == address && it.focused }) {
            latestFocused()
            return
        }
        selection.request(address)
        latestInvoke(action)
    }
    // The coordinator owns the observers (N11): a confirmed focus closes the
    // picker, and the verdict text renders from its state, never a local timer.
    LaunchedEffect(snapshot, enabled) { selection.observe(snapshot, enabled) }
    LaunchedEffect(selection.accepted) { if (selection.consumeAcceptance() != null) latestFocused() }
    val feedback = when {
        selection.failure != null -> when (selection.failure) {
            SessionSelectionFailure.WindowGone -> fineWindowGone
            SessionSelectionFailure.Unavailable -> fineControlsUnavailable
            SessionSelectionFailure.Unconfirmed -> fineUnconfirmed
            else -> null
        }
        else -> null
    }
    Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                fineWindows,
                Modifier.weight(1f),
                style = if (compact) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium,
            )
            Text(snapshot.windows.distinctBy { it.address }.size.toString(), style = MaterialTheme.typography.labelMedium)
            if (onPinToggle != null) {
                IconButton(onClick = onPinToggle) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Pin,
                        if (pinned) "Unpin Windows panel" else "Pin Windows panel to left",
                        tint = if (pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onClose) { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, fineCloseWindows) }
        }
        LuminaSearchField(
            autoFocus = !compact, // The docked sidebar must not take keys from the remote screen.
            query = query,
            onQueryChange = {
                query = it
                highlighted = null
            },
            label = fineFindWindow,
            modifier = Modifier.padding(horizontal = 12.dp),
            onSubmit = { highlighted?.let(::select) },
            fieldModifier = Modifier.onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionDown, Key.DirectionUp -> {
                        val old = candidates.indexOfFirst { it.address == highlighted }
                        val index = if (event.key == Key.DirectionDown) {
                            (old + 1).coerceAtMost(candidates.lastIndex)
                        } else if (old < 0) {
                            candidates.lastIndex
                        } else {
                            (old - 1).coerceAtLeast(0)
                        }
                        candidates.getOrNull(index)?.let { candidate ->
                            highlighted = candidate.address
                            val groupIndex = groups.indexOfFirst { g -> g.workspaceId == candidate.workspaceId }
                            // Empty workspaces render one honest row each (RVW-S); count them
                            // so the highlighted row lands exactly, not one row off.
                            val emptyRows = groups.subList(0, groupIndex).count { it.windows.isEmpty() }
                            scope.launch { list.scrollToItem(index + groupIndex + emptyRows + 1) }
                        }
                        true
                    }
                    Key.Enter -> {
                        highlighted?.let(::select)
                        true
                    }
                    Key.Escape -> {
                        onClose()
                        true
                    }
                    else -> false
                }
            },
        )
        // Reserve one quiet status line. Host acknowledgements must not move
        // the search field or the windows underneath a pointer.
        Box(Modifier.fillMaxWidth().height(24.dp).padding(horizontal = 12.dp)) {
            feedback?.let {
                Text(
                    it,
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        LazyColumn(state = list, modifier = Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
            if (groups.isEmpty()) {
                item {
                    Column(Modifier.padding(vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (query.isBlank()) fineNoWindows else fineNoMatches, style = MaterialTheme.typography.bodyMedium)
                        if (query.isNotBlank()) {
                            OmarchyTextButton(onClick = {
                                query = ""
                                highlighted = null
                            }) { Text("Show all windows") }
                        }
                    }
                }
            }
            groups.forEach { group ->
                item(key = "workspace:${group.workspaceId}") {
                    OmarchyTextButton(
                        onClick = {
                            latestInvoke(DesktopCompanionAction("workspace", group.workspaceId.toString()).scopedTo(latestSnapshot))
                        },
                        enabled = enabled && snapshot.workspaces.any { it.id == group.workspaceId },
                        modifier = Modifier.fillMaxWidth().padding(
                            top = 12.dp,
                        ).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .025f))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant).heightIn(min = 40.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                    ) {
                        // "01 Code": the workspace number in the accent, as Hyprland's bar shows it.
                        Text(
                            group.workspaceId.toString().padStart(2, '0'),
                            Modifier.padding(end = 8.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            if (group.name == group.workspaceId.toString()) "Workspace" else group.name,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(group.windows.size.toString(), style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (group.windows.isEmpty()) {
                    // The workspace exists; it just has nothing in it (RVW-S).
                    item(key = "workspace-empty:${group.workspaceId}") {
                        Text(
                            fineWorkspaceEmpty,
                            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(group.windows, key = { "${snapshot.generation}:${it.address}" }) { window ->
                    PickerWindowRow(
                        window,
                        snapshot,
                        enabled,
                        window.address == highlighted,
                        window.address == pending,
                        onFocus = { highlighted = window.address },
                        onSelect = { select(window.address) },
                        invoke = invoke,
                        compact = compact,
                        groupLast = window.address == group.windows.lastOrNull()?.address,
                    )
                }
            }
        }
        HorizontalDivider()
        OmarchyTextButton(onClick = onArrange, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(fineArrange) }
    }
}

@Composable
private fun PickerWindowRow(
    window: DesktopCompanionWindow,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    highlighted: Boolean,
    pending: Boolean,
    onFocus: () -> Unit,
    onSelect: () -> Unit,
    invoke: (DesktopCompanionAction) -> Unit,
    compact: Boolean,
    groupLast: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    var options by remember(window.address, snapshot.generation) { mutableStateOf(false) }
    val title = window.title.ifBlank { window.app.ifBlank { "Untitled window" } }
    Row(
        Modifier.fillMaxWidth().background(if (window.focused) colors.primary.copy(alpha = .14f) else colors.surface)
            .drawBehind {
                val line = colors.outlineVariant
                drawLine(line, Offset.Zero, Offset(0f, size.height), 1.dp.toPx())
                drawLine(line, Offset(size.width, 0f), Offset(size.width, size.height), 1.dp.toPx())
                drawLine(
                    line.copy(alpha = if (groupLast) line.alpha else .12f),
                    Offset(if (groupLast) 0f else 46.dp.toPx(), size.height),
                    Offset(size.width, size.height),
                    1.dp.toPx(),
                )
                if (window.focused) {
                    drawLine(
                        colors.primary,
                        Offset(1.dp.toPx(), 12.dp.toPx()),
                        Offset(
                            1.dp.toPx(),
                            size.height - 12.dp.toPx(),
                        ),
                        2.dp.toPx(),
                    )
                }
            }
            .then(if (highlighted) Modifier.border(1.dp, colors.primary) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = if (compact) 60.dp else 65.dp).onFocusChanged { if (it.isFocused) onFocus() }
                .clickable(enabled = enabled, role = Role.Button, onClick = onSelect).padding(horizontal = 9.dp, vertical = 6.dp)
                .semantics {
                    contentDescription = "Open $title, ${window.app}"
                    selected = window.focused
                    if (pending) stateDescription = "Waiting for computer"
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val icon = remember(window.icon) { window.icon?.let { decodeCompanionIcon(it.dataBase64, it.mimeType, it.width, it.height) } }
            Surface(
                color = colors.primary.copy(alpha = .07f),
                shape = RoundedCornerShape(4.dp),
                border = BorderStroke(1.dp, colors.primary.copy(alpha = .20f)),
                modifier = Modifier.size(if (compact) 28.dp else 33.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    if (icon !=
                        null
                    ) {
                        Image(icon, null, Modifier.size(20.dp))
                    } else {
                        Icon(
                            windowAppIcon(window.app),
                            null,
                            Modifier.size(18.dp),
                            tint = colors.primary,
                        )
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    title,
                    style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    window.app.ifBlank { "Window" },
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = if (compact) 10.sp else 11.sp),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (pending) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            } else if (window.focused && !compact) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Check, "Current window", Modifier.size(16.dp), tint = colors.primary)
            }
        }
        Box {
            IconButton(onClick = {
                options = true
            }, enabled = enabled) { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.More, "Options for $title") }
            OmarchyDropdownMenu(options, { options = false }) {
                DropdownMenuItem(text = { Text("Open window") }, onClick = {
                    options = false
                    onSelect()
                })
                val displayTarget = LocalClientDisplayTarget.current
                // The client-sized output is experimental (features.virtualDisplayLab, default off).
                if (enabled && snapshot.supported && LocalVirtualDisplayLab.current) {
                    DropdownMenuItem(text = { Text("Open on this device") }, onClick = {
                        options = false
                        invoke(appModeAction(snapshot, window.address, displayTarget).scopedTo(snapshot))
                    })
                }
                if ("move_window_to_workspace" in snapshot.capabilities) {
                    snapshot.workspaces.filter { it.id > 0 && it.id != window.workspaceId }.forEach { workspace ->
                        DropdownMenuItem(text = { Text("Move to ${workspace.name.ifBlank { "Workspace ${workspace.id}" }}") }, onClick = {
                            options = false
                            companionMoveAction(snapshot, enabled, window.address, workspace.id)?.let { invoke(it.scopedTo(snapshot)) }
                        })
                    }
                }
                if ("window_state" in snapshot.capabilities) {
                    DropdownMenuItem(text = { Text(if (window.floating) "Tile window" else "Float window") }, onClick = {
                        options = false
                        companionWindowStateAction(snapshot, enabled, "floating_window", window.address)?.let {
                            invoke(it.scopedTo(snapshot))
                        }
                    })
                }
            }
        }
    }
}

/** A line icon for a Hyprland window class, matched loosely ("com.mitchellh.ghostty", "Alacritty", "code-oss"). */
internal fun windowAppIcon(app: String): androidx.compose.ui.graphics.vector.ImageVector {
    val icons = com.lumina.ui.components.home.OmarchyHomeIcons
    val name = app.lowercase()
    fun has(vararg keys: String) = keys.any { it in name }
    return when {
        has("ghostty", "alacritty", "kitty", "foot", "wezterm", "terminal", "konsole") -> icons.Terminal
        has("nvim", "neovim", "code", "zed", "idea", "jetbrains", "helix", "emacs") -> icons.Code
        has("chrom", "firefox", "brave", "zen", "librewolf", "vivaldi", "browser") -> icons.Globe
        has("nautilus", "thunar", "dolphin", "files", "yazi") -> icons.Folder
        has("signal", "discord", "slack", "telegram", "whatsapp", "element") -> icons.Chat
        has("obsidian", "typora", "notes", "libreoffice", "writer") -> icons.File
        else -> icons.Square
    }
}
