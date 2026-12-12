package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.home.OmarchyHomeIcons
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaIconSize
import org.jetbrains.compose.resources.stringResource

internal data class SessionMenuAction(
    val label: String,
    val enabled: Boolean = true,
    val unavailableReason: String? = null,
    val selected: Boolean? = null,
    val id: String? = null,
    val onClick: () -> Unit,
)

internal data class SessionMenuGroup(val title: String, val icon: ImageVector, val actions: List<SessionMenuAction>, val id: String? = null)

/** One anchored menu, one level of sections. Browsing never invokes a remote action. */
@Composable
internal fun SessionMoreMenu(
    groups: List<SessionMenuGroup>,
    undo: SessionMenuAction?,
    /** Rows above the sections, with their icons (the phone bar puts Search here). */
    leading: List<Pair<SessionMenuAction, ImageVector>> = emptyList(),
    onSettings: () -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (open: () -> Unit) -> Unit,
) {
    val l10nBackToSessionMenu = stringResource(Res.string.session_back_to_session_menu)
    var expanded by remember { mutableStateOf(false) }
    var section by remember { mutableStateOf<String?>(null) }
    val menuFocus = remember { FocusRequester() }
    fun dismiss() {
        expanded = false
        section = null
    }
    content {
        section = null
        expanded = true
    }
    val group = groups.firstOrNull { it.title == section }
    // Section navigation retires the focused row; keep keyboard input inside the menu.
    LaunchedEffect(expanded, section) {
        if (expanded) menuFocus.requestFocus()
    }
    OmarchyDropdownMenu(
        expanded = expanded,
        onDismissRequest = ::dismiss,
        onEscapeRequest = {
            if (group == null) dismiss() else section = null
        },
        modifier = modifier.width(280.dp).focusRequester(menuFocus).onPreviewKeyEvent { event ->
            if (group != null && event.type == KeyEventType.KeyDown && event.key == Key.DirectionLeft) {
                section = null
                true
            } else {
                false
            }
        },
    ) {
        if (group == null) {
            if (leading.isNotEmpty()) {
                leading.forEach { (action, icon) -> SessionMenuActionRow(action, ::dismiss, icon) }
                HorizontalDivider()
            }
            groups.filter { it.actions.isNotEmpty() }.forEach { item ->
                OmarchyDropdownMenuItem(
                    text = { Text(item.title) },
                    leadingIcon = { Icon(item.icon, null, Modifier.size(LuminaIconSize.Medium)) },
                    // A chevron opens a section, as folders do in Tools and Settings.
                    trailingIcon = { Icon(OmarchyHomeIcons.Forward, null, Modifier.size(LuminaIconSize.Small)) },
                    onClick = { section = item.title },
                    modifier = item.id?.let { Modifier.testTag(it) } ?: Modifier,
                )
            }
            undo?.let { SessionMenuActionRow(it, ::dismiss, OmarchyHomeIcons.Replay) }
            SessionMenuActionRow(
                SessionMenuAction(stringResource(Res.string.settings_title), onClick = onSettings),
                ::dismiss,
                OmarchyHomeIcons.Settings,
            )
            HorizontalDivider()
            SessionMenuActionRow(
                SessionMenuAction(stringResource(Res.string.session_reconnect), onClick = onReconnect),
                ::dismiss,
                OmarchyHomeIcons.Refresh,
            )
            SessionMenuActionRow(
                SessionMenuAction(stringResource(Res.string.common_disconnect), onClick = onDisconnect),
                ::dismiss,
                OmarchyHomeIcons.Power,
                destructive = true,
            )
        } else {
            OmarchyDropdownMenuItem(
                text = { Text(group.title, color = MaterialTheme.colorScheme.primary) },
                leadingIcon = { Icon(OmarchyHomeIcons.Back, null, Modifier.size(LuminaIconSize.Medium)) },
                modifier = Modifier.semantics { stateDescription = l10nBackToSessionMenu },
                onClick = { section = null },
            )
            HorizontalDivider()
            group.actions.forEach { SessionMenuActionRow(it, ::dismiss, indent = true) }
        }
    }
}

@Composable
private fun SessionMenuActionRow(
    action: SessionMenuAction,
    onDismiss: () -> Unit,
    icon: ImageVector? = null,
    /** Ends the session: the same red power mark as the session tools panel. */
    destructive: Boolean = false,
    /** Submenu rows line their text up with the section title above them. */
    indent: Boolean = false,
) {
    val l10nUnavailable = stringResource(Res.string.common_unavailable)
    val tint = if (destructive) MaterialTheme.colorScheme.error else androidx.compose.ui.graphics.Color.Unspecified
    OmarchyDropdownMenuItem(
        text = {
            Column {
                Text(action.label, color = if (destructive) tint else androidx.compose.ui.graphics.Color.Unspecified)
                if (!action.enabled && action.unavailableReason != null) {
                    Text(action.unavailableReason, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        enabled = action.enabled,
        leadingIcon =
        icon?.let {
            { Icon(it, null, Modifier.size(LuminaIconSize.Medium), tint = if (destructive) tint else LocalContentColor.current) }
        }
            ?: if (indent) ({ androidx.compose.foundation.layout.Spacer(Modifier.size(20.dp)) }) else null,
        modifier = (action.id?.let { Modifier.testTag(it) } ?: Modifier).semantics {
            action.selected?.let { selected = it }
            action.unavailableReason?.let { stateDescription = l10nUnavailable.fill(it) }
        },
        trailingIcon = {
            if (action.selected == true) Icon(OmarchyHomeIcons.Check, null, Modifier.size(LuminaIconSize.Medium))
        },
        onClick = {
            onDismiss()
            action.onClick()
        },
    )
}
