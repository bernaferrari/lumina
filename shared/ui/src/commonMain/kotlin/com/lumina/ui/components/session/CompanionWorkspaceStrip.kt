package com.lumina.ui.components.session

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.ui.components.LuminaTooltip
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/**
 * The host's workspaces as Omarchy's bar shows them: numbered squares, the active one filled
 * with the accent, empty ones dimmed. Tapping one switches the remote desktop to it.
 */
@Composable
internal fun CompanionWorkspaceStrip(
    snapshot: DesktopCompanionSnapshot?,
    enabled: Boolean,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    /** Thumb-sized cells for touch screens, where the strip sits in the bottom controls. */
    touch: Boolean = false,
    /** Opens the host's Omarchy menu; leads the strip as the menu button leads Waybar. */
    onMenu: (() -> Unit)? = null,
) {
    val l10nOmarchyMenu = stringResource(Res.string.session_omarchy_menu)
    val workspaces = snapshot?.workspaces.orEmpty().filter { it.id > 0 }.distinctBy { it.id }.sortedBy { it.id }
    if (workspaces.isEmpty()) return
    Row(
        modifier.horizontalScroll(rememberScrollState()).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(if (touch) 8.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onMenu != null && snapshot?.menu?.isNotEmpty() == true) {
            LuminaTooltip(l10nOmarchyMenu) { MenuCell(enabled, touch, onMenu) }
            // Waybar keeps a little air between the menu and the workspaces.
            Box(Modifier.size(if (touch) 4.dp else 2.dp))
        }
        workspaces.forEachIndexed { index, workspace ->
            val slot = if (workspace.monitor != null) (workspace.id - 1) % 10 + 1 else workspace.id
            val monitor = workspace.monitor
            if (monitor != null && (index == 0 || workspaces[index - 1].monitor != monitor)) {
                Text(monitor, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 4.dp))
            }
            val name = workspace.name.takeIf { it.isNotBlank() && it != workspace.id.toString() }
            val label = if (name == null) {
                stringResource(Res.string.session_workspace, slot)
            } else {
                stringResource(Res.string.sui_workspace_named, slot, name)
            }
            LuminaTooltip(stringResource(Res.string.sui_workspace_shortcut_tooltip, label, workspace.id.takeIf { it <= 9 } ?: "←/→")) {
                WorkspaceCell(
                    if (workspace.monitor !=
                        null
                    ) {
                        (workspace.id - 1) % 10 + 1
                    } else {
                        workspace.id
                    },
                    workspace.active,
                    workspace.windows > 0,
                    enabled,
                    label,
                    touch,
                ) { onSelect(workspace.id) }
            }
        }
    }
}

@Composable
private fun WorkspaceCell(
    id: Int,
    active: Boolean,
    occupied: Boolean,
    enabled: Boolean,
    label: String,
    touch: Boolean,
    onClick: () -> Unit,
) {
    val l10nCurrent = stringResource(Res.string.session_current)
    val l10nHasWindows = stringResource(Res.string.session_has_windows)
    val l10nEmpty = stringResource(Res.string.session_empty)
    val colors = MaterialTheme.colorScheme
    val fill by animateColorAsState(if (active) colors.primary else colors.surfaceContainerHigh.copy(alpha = 0f), tween(160))
    val ink by animateColorAsState(
        when {
            active -> colors.onPrimary
            occupied -> colors.onSurface
            else -> colors.onSurfaceVariant.copy(alpha = 0.6f)
        },
        tween(160),
    )
    val shape = RoundedCornerShape(3.dp)
    Box(
        Modifier.heightIn(min = if (touch) 44.dp else 30.dp).widthIn(min = if (touch) 44.dp else 30.dp).clip(shape).background(fill)
            .border(1.dp, if (active) colors.primary else colors.outlineVariant.copy(alpha = if (occupied) 0.9f else 0.4f), shape)
            .selectable(selected = active, enabled = enabled && !active, role = Role.Tab, onClick = onClick)
            .semantics {
                contentDescription = label
                stateDescription = if (active) {
                    l10nCurrent
                } else if (occupied) {
                    l10nHasWindows
                } else {
                    l10nEmpty
                }
            }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            id.toString(),
            color = ink,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = if (touch) 15.sp else 12.sp, letterSpacing = 0.sp),
        )
    }
}

@Composable
private fun MenuCell(enabled: Boolean, touch: Boolean, onClick: () -> Unit) {
    val localizedOmarchyMenu = stringResource(Res.string.ui_omarchy_menu_794f83)

    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(3.dp)
    Box(
        Modifier.heightIn(min = if (touch) 44.dp else 30.dp).widthIn(min = if (touch) 44.dp else 30.dp).clip(shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag("session-menu").semantics { contentDescription = localizedOmarchyMenu },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            com.lumina.ui.components.home.OmarchyHomeIcons.Apps,
            null,
            Modifier.size(if (touch) 22.dp else 17.dp),
            tint = if (enabled) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.5f),
        )
    }
}

/** The workspace [delta] steps from the active one, wrapping around, or null without workspaces. */
internal fun adjacentWorkspace(snapshot: DesktopCompanionSnapshot?, delta: Int): Int? {
    val monitor = snapshot?.workspaces?.firstOrNull { it.active }?.monitor
    val ids = snapshot?.workspaces.orEmpty().filter {
        it.id > 0 && (monitor == null || it.monitor == monitor)
    }.map { it.id }.distinct().sorted()
    if (ids.isEmpty()) return null
    val current = snapshot?.workspaces?.firstOrNull { it.active }?.id
    val index = ids.indexOf(current).takeIf { it >= 0 } ?: return ids.first()
    return ids[(index + delta).mod(ids.size)]
}

/** What a deck keyboard shortcut asks for. Ctrl+Alt keeps them clear of the remote's own bindings. */
internal sealed interface DeckShortcut {
    data class Workspace(val id: Int) : DeckShortcut
    data class StepWorkspace(val delta: Int) : DeckShortcut
    data object Palette : DeckShortcut
    data object Windows : DeckShortcut
}

/**
 * Deck shortcuts demand exactly Ctrl+Alt. Shift or Super (Meta) makes the chord the
 * remote's own binding — it must pass through untouched instead of triggering ours.
 */
internal fun deckShortcutModifiers(ctrl: Boolean, alt: Boolean, shift: Boolean, meta: Boolean): Boolean = ctrl && alt && !shift && !meta

internal fun deckShortcut(event: KeyEvent): DeckShortcut? {
    if (event.type != KeyEventType.KeyDown ||
        !deckShortcutModifiers(event.isCtrlPressed, event.isAltPressed, event.isShiftPressed, event.isMetaPressed)
    ) {
        return null
    }
    return when (event.key) {
        Key.DirectionLeft -> DeckShortcut.StepWorkspace(-1)
        Key.DirectionRight -> DeckShortcut.StepWorkspace(1)
        Key.Spacebar -> DeckShortcut.Palette
        Key.W -> DeckShortcut.Windows
        Key.One -> DeckShortcut.Workspace(1)
        Key.Two -> DeckShortcut.Workspace(2)
        Key.Three -> DeckShortcut.Workspace(3)
        Key.Four -> DeckShortcut.Workspace(4)
        Key.Five -> DeckShortcut.Workspace(5)
        Key.Six -> DeckShortcut.Workspace(6)
        Key.Seven -> DeckShortcut.Workspace(7)
        Key.Eight -> DeckShortcut.Workspace(8)
        Key.Nine -> DeckShortcut.Workspace(9)
        else -> null
    }
}

/** What handling the Windows shortcut changes; the Windows button routes through the same. */
internal data class DeckWindowsNavigation(val sidebarShown: Boolean, val toolPage: String?)

/**
 * Windows is one adaptive action: wide layouts dock the windows sidebar (closing it also
 * dismisses the tool pages it replaces); narrow layouts open the windows overview page.
 */
internal fun deckWindowsNavigation(wide: Boolean, sidebarShown: Boolean, toolPage: String?): DeckWindowsNavigation = if (wide) {
    val shown = !sidebarShown
    DeckWindowsNavigation(shown, if (shown) toolPage else null)
} else {
    DeckWindowsNavigation(sidebarShown, "overview")
}
