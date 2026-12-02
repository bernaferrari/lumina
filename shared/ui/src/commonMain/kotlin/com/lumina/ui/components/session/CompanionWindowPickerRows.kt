package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.protocol.*
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * A workspace's heading: its number and name (tap to switch to it), and a map of how its
 * windows are tiled. The whole group lights up when a dragged window would move here.
 */
@Composable
internal fun WorkspaceHeader(
    group: WindowPickerGroup,
    mapWindows: List<DesktopCompanionWindow>,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    compact: Boolean,
    moveTarget: Boolean,
    controller: WindowArrangeController,
    reducedMotion: Boolean,
    first: Boolean,
    onSwitch: () -> Unit,
    onFocusWindow: (String) -> Unit,
    dragSource: @Composable Modifier.(String) -> Modifier,
    modifier: Modifier = Modifier,
) {
    val l10nEmpty = stringResource(Res.string.session_empty)
    val l10nMoveHere = stringResource(Res.string.session_move_here)
    val l10nWorkspaceNumber = stringResource(Res.string.session_workspace)
    val colors = MaterialTheme.colorScheme
    val workspace = snapshot.workspaces.firstOrNull { it.id == group.workspaceId }
    val active = workspace?.active == true
    val border by animateColorAsState(if (moveTarget) colors.primary else colors.outlineVariant, tween(if (reducedMotion) 0 else 140))
    val fill by animateColorAsState(
        if (moveTarget) colors.primary.copy(alpha = 0.10f) else colors.onSurface.copy(alpha = 0.025f),
        tween(if (reducedMotion) 0 else 140),
    )
    // An unnamed workspace reads by what's on it ("nvim · Alacritty"), not "Workspace" again.
    val name = when (val groupName = group.name) {
        null -> l10nWorkspaceNumber.fill(group.workspaceId)
        group.workspaceId.toString() ->
            group.windows.map { windowAppName(it.app).ifBlank { it.title } }.filter { it.isNotBlank() }.distinct().joinToString(" · ")
                .ifBlank { l10nEmpty }
        else -> groupName
    }
    val minimizedGroup = group.windows.isNotEmpty() && group.windows.all { it.minimized }
    val displayName = when {
        minimizedGroup -> stringResource(Res.string.desktop_minimized_windows)
        !compact && (group.name == null || group.name == group.workspaceId.toString()) -> stringResource(Res.string.ui_workspace_87bb59)
        else -> name
    }
    val windowCount = group.windows.size
    val headerDescription = pluralStringResource(
        if (active) Res.plurals.sui_workspace_header_current else Res.plurals.sui_workspace_header,
        windowCount,
        group.workspaceId,
        name,
        windowCount,
    )
    Column(modifier.fillMaxWidth().padding(top = if (first) 0.dp else 12.dp).background(fill).border(1.dp, border)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(enabled = enabled && workspace != null && !minimizedGroup, role = Role.Button, onClick = onSwitch)
                .semantics {
                    contentDescription = if (minimizedGroup) displayName else headerDescription
                }
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // "1 Code": the workspace number in the accent, as Hyprland's bar shows it; the
            // current workspace's number is filled, like the bar's active square.
            Box(
                Modifier.background(
                    if (active) colors.primary else androidx.compose.ui.graphics.Color.Transparent,
                    LuminaCorners.Control,
                )
                    .padding(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Text(
                    if (minimizedGroup) "" else group.workspaceId.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (active) colors.onPrimary else colors.primary,
                )
            }
            Text(
                displayName,
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (moveTarget) l10nMoveHere else group.windows.size.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = if (moveTarget) colors.primary else colors.onSurfaceVariant,
            )
        }
        if (mapWindows.isNotEmpty()) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) {
                WorkspaceMiniMap(
                    windows = mapWindows,
                    controller = controller,
                    isMoveTarget = moveTarget,
                    maxHeight = if (compact || maxWidth < 480.dp) 88.dp else 112.dp,
                    reducedMotion = reducedMotion,
                    enabled = enabled,
                    onFocus = onFocusWindow,
                    dragSource = dragSource,
                )
            }
        }
    }
}

@Composable
internal fun PickerWindowRow(
    window: DesktopCompanionWindow,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    highlighted: Boolean,
    pending: Boolean,
    onFocus: () -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    onSelect: () -> Unit,
    invoke: (DesktopCompanionAction) -> Unit,
    compact: Boolean,
    groupLast: Boolean,
    controller: WindowArrangeController,
    moveTarget: Boolean,
    swapEdge: CompanionWindowReorderPlacement?,
    abilities: WindowArrangeAbilities,
    onKey: (KeyEvent) -> Boolean,
    onCommit: (String, WindowDropTarget) -> Unit,
    onWindowState: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val l10nUntitledWindow = stringResource(Res.string.session_untitled_window)
    val l10nOpen = stringResource(Res.string.session_open)
    val l10nWaitingForComputer = stringResource(Res.string.session_waiting_for_computer)
    val l10nLifted = stringResource(Res.string.session_lifted)
    val l10nMoveTo = stringResource(Res.string.session_move_to)
    val l10nToggleFullscreen = stringResource(Res.string.session_toggle_fullscreen)
    val l10nTileWindow = stringResource(Res.string.session_tile_window)
    val l10nFloatWindow = stringResource(Res.string.session_float_window)
    val l10nWindow = stringResource(Res.string.session_window)
    val l10nOptionsFor = stringResource(Res.string.session_options_for)
    val l10nWorkspace = stringResource(Res.string.session_workspace)
    val workspaceMoveLabels = snapshot.workspaces.associate { it.id to workspaceLabel(snapshot, it.id).asString() }
    val localizedCurrentWindow = stringResource(Res.string.ui_current_window_eaa1ee)
    val l10nFullscreenKey = stringResource(Res.string.session_fullscreen_key)
    val l10nTileKey = stringResource(Res.string.session_tile_key)
    val l10nKeyboardShortcut = stringResource(Res.string.session_keyboard_shortcut)

    val colors = MaterialTheme.colorScheme

    /** A menu item's key hint; screen readers hear "Keyboard shortcut: F", not a bare letter. */
    @Composable
    fun keyHint(key: String) = Text(
        key,
        Modifier.semantics { contentDescription = l10nKeyboardShortcut.fill(key) },
        style = MaterialTheme.typography.labelSmall,
        color = colors.onSurfaceVariant,
    )

    var positionOpen by remember(window.address, snapshot.generation) { mutableStateOf(false) }
    if (positionOpen) {
        FloatingWindowPositionEditor(window, { positionOpen = false }) { target ->
            invoke(DesktopCompanionAction("move_floating_window", target).scopedTo(snapshot))
            positionOpen = false
        }
    }
    var options by remember(window.address, snapshot.generation) { mutableStateOf(false) }
    val title = window.title.ifBlank { windowAppName(window.app).ifBlank { l10nUntitledWindow } }
    val lifted = controller.lifted(window.address)
    val grabbed = lifted && controller.keyboard
    val interaction = remember { MutableInteractionSource() }
    val hovering by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    var rowFocused by remember(window.address) { mutableStateOf(false) }
    var optionsFocused by remember(window.address) { mutableStateOf(false) }
    DisposableEffect(hovering) {
        if (hovering) controller.hovered = window.address
        onDispose { if (controller.hovered == window.address) controller.hovered = null }
    }
    val mapHover = controller.hovered == window.address && !hovering
    val activeWorkspace = snapshot.workspaces.firstOrNull { it.active }?.id
    val itemActive = enabled && (hovering || rowFocused || optionsFocused)
    val background = when {
        grabbed || (enabled && pressed) -> colors.primary.copy(alpha = .16f)
        window.focused && itemActive -> colors.primary.copy(alpha = .20f)
        window.focused -> colors.primary.copy(alpha = .14f)
        moveTarget -> colors.primary.copy(alpha = .06f)
        itemActive || mapHover -> colors.onSurface.copy(alpha = .06f)
        else -> colors.surface
    }
    Row(
        modifier.fillMaxWidth()
            .alpha(if (lifted && controller.dragging) 0.4f else 1f)
            // The row owns hover/focus treatment. Its app glyph is decorative,
            // while More keeps its own independently reachable button.
            .hoverable(interaction, enabled = enabled)
            .background(background)
            .drawBehind {
                val line = if (moveTarget) colors.primary else colors.outlineVariant
                if (moveTarget) {
                    drawLine(line, Offset.Zero, Offset(0f, size.height), 1.dp.toPx())
                    drawLine(line, Offset(size.width, 0f), Offset(size.width, size.height), 1.dp.toPx())
                }
                drawLine(
                    line.copy(alpha = if (groupLast) line.alpha else .5f),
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
                // Where a swap would put the lifted window: a bar on this row's near edge.
                swapEdge?.let { edge ->
                    val y = if (edge == CompanionWindowReorderPlacement.BEFORE) 1.dp.toPx() else size.height - 1.dp.toPx()
                    drawLine(colors.primary, Offset(0f, y), Offset(size.width, y), 3.dp.toPx())
                }
            }
            .then(if (highlighted || grabbed || rowFocused || optionsFocused) Modifier.border(1.dp, colors.primary) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = if (compact) 60.dp else 65.dp)
                .onFocusChanged {
                    rowFocused = it.isFocused
                    if (it.isFocused) onFocus()
                    onFocusChanged(it.isFocused)
                }
                .onPreviewKeyEvent(onKey)
                .windowDragSource(
                    controller,
                    window.address,
                    abilities.any,
                    200.dp,
                    LocalPinnableContainer.current,
                    onDrop = onCommit,
                    onCancel = {},
                )
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onSelect,
                ).padding(horizontal = 8.dp, vertical = 6.dp)
                .semantics {
                    contentDescription = l10nOpen.fill(title, windowAppName(window.app))
                    selected = window.focused
                    if (pending) stateDescription = l10nWaitingForComputer
                    if (grabbed) stateDescription = l10nLifted
                    // The same arrangements as dragging, for assistive technology.
                    customActions = buildList {
                        if (abilities.move) {
                            snapshot.workspaces.filter { it.id > 0 && it.id != window.workspaceId }.forEach { workspace ->
                                add(
                                    CustomAccessibilityAction(l10nMoveTo.fill(workspaceMoveLabels[workspace.id].orEmpty())) {
                                        onCommit(window.address, WindowDropTarget.Move(workspace.id))
                                        true
                                    },
                                )
                            }
                        }
                        if (abilities.windowState && window.workspaceId == activeWorkspace) {
                            add(
                                CustomAccessibilityAction(l10nToggleFullscreen) {
                                    onWindowState("fullscreen_window")
                                    true
                                },
                            )
                            add(
                                CustomAccessibilityAction(if (window.floating) l10nTileWindow else l10nFloatWindow) {
                                    onWindowState("floating_window")
                                    true
                                },
                            )
                        }
                    }
                },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                modifier = Modifier.size(if (compact) 28.dp else 33.dp),
                contentAlignment = Alignment.Center,
            ) {
                WindowAppGlyph(window, if (compact) 18.dp else 20.dp, colors.primary)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (window.focused) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    windowAppName(window.app).ifBlank { l10nWindow }.let { app ->
                        if (window.floating) stringResource(Res.string.sui_window_app_floating, app) else app
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (pending) {
                com.lumina.ui.components.LuminaLoadingIndicator(size = 16.dp)
            } else if (grabbed) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Drag, null, Modifier.size(LuminaIconSize.Small), tint = colors.primary)
            } else if (window.focused) {
                Icon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                    localizedCurrentWindow,
                    Modifier.size(LuminaIconSize.Small),
                    tint = colors.primary,
                )
            }
        }
        Box {
            IconButton(
                onClick = { options = true },
                enabled = enabled,
                modifier = Modifier.onFocusChanged { optionsFocused = it.isFocused },
            ) { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.More, l10nOptionsFor.fill(title)) }
            OmarchyDropdownMenu(options, { options = false }) {
                OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.ui_open_window_14fc93)) }, onClick = {
                    options = false
                    onSelect()
                })
                if ("minimize_window" in snapshot.capabilities && window.workspaceId == activeWorkspace && !window.minimized) {
                    OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.desktop_minimize)) }, onClick = {
                        options = false
                        invoke(DesktopCompanionAction("minimize_window", window.address).scopedTo(snapshot))
                    })
                }
                if ("restore_window" in snapshot.capabilities && window.minimized) {
                    OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.desktop_restore)) }, onClick = {
                        options = false
                        invoke(DesktopCompanionAction("restore_window", window.address).scopedTo(snapshot))
                    })
                }
                if ("move_floating_window" in snapshot.capabilities && window.floating && window.workspaceId == activeWorkspace) {
                    OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.desktop_position)) }, onClick = {
                        options = false
                        positionOpen = true
                    })
                    listOf(
                        Res.string.desktop_move_left to (-40 to 0),
                        Res.string.desktop_move_right to (40 to 0),
                        Res.string.desktop_move_up to (0 to -40),
                        Res.string.desktop_move_down to (0 to 40),
                    ).forEach { (label, delta) ->
                        OmarchyDropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                            options = false
                            invoke(
                                DesktopCompanionAction(
                                    "move_floating_window",
                                    "${window.address}@${(window.x ?: 0) + delta.first},${(window.y ?: 0) + delta.second}",
                                ).scopedTo(snapshot),
                            )
                        })
                    }
                }
                val displayTarget = LocalClientDisplayTarget.current
                // The client-sized output is experimental (features.virtualDisplayLab, default off).
                if (enabled && snapshot.supported && LocalVirtualDisplayLab.current) {
                    OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.ui_open_on_this_device_6229d5)) }, onClick = {
                        options = false
                        invoke(appModeAction(snapshot, window.address, displayTarget).scopedTo(snapshot))
                    })
                }
                if (abilities.move) {
                    snapshot.workspaces.filter { it.id > 0 && it.id != window.workspaceId }.forEach { workspace ->
                        OmarchyDropdownMenuItem(
                            text = { Text(l10nMoveTo.fill(workspace.name.ifBlank { l10nWorkspace.fill(workspace.id) })) },
                            trailingIcon = if (workspace.id in 1..9) {
                                { keyHint(workspace.id.toString()) }
                            } else {
                                null
                            },
                            onClick = {
                                options = false
                                onCommit(window.address, WindowDropTarget.Move(workspace.id))
                            },
                        )
                    }
                }
                if ("close_window" in snapshot.capabilities && window.workspaceId == activeWorkspace && !window.minimized) {
                    OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.close)) }, onClick = {
                        options = false
                        onWindowState("close_window")
                    })
                }
                if (abilities.windowState && window.workspaceId == activeWorkspace) {
                    OmarchyDropdownMenuItem(
                        text = { Text(stringResource(Res.string.session_toggle_fullscreen)) },
                        trailingIcon = { keyHint(l10nFullscreenKey) },
                        onClick = {
                            options = false
                            onWindowState("fullscreen_window")
                        },
                    )
                    OmarchyDropdownMenuItem(
                        text = { Text(if (window.floating) l10nTileWindow else l10nFloatWindow) },
                        trailingIcon = { keyHint(l10nTileKey) },
                        onClick = {
                            options = false
                            onWindowState("floating_window")
                        },
                    )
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
