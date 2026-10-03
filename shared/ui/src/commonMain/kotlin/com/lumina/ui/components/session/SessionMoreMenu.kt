package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.home.OmarchyHomeIcons

internal data class SessionMenuAction(
    val label: String,
    val enabled: Boolean = true,
    val unavailableReason: String? = null,
    val selected: Boolean? = null,
    val onClick: () -> Unit,
)

internal data class SessionMenuGroup(val title: String, val icon: ImageVector, val actions: List<SessionMenuAction>)

/** One anchored menu, one level of sections. Browsing never invokes a remote action. */
@Composable
internal fun SessionMoreMenu(
    groups: List<SessionMenuGroup>,
    undo: SessionMenuAction?,
    onSettings: () -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (open: () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var section by remember { mutableStateOf<String?>(null) }
    fun dismiss() {
        expanded = false
        section = null
    }
    content {
        section = null
        expanded = true
    }
    val group = groups.firstOrNull { it.title == section }
    OmarchyDropdownMenu(
        expanded = expanded,
        onDismissRequest = ::dismiss,
        modifier = modifier.width(280.dp).onPreviewKeyEvent { event ->
            if (group != null && event.type == KeyEventType.KeyDown && event.key in listOf(Key.Escape, Key.DirectionLeft)) {
                section = null
                true
            } else {
                false
            }
        },
    ) {
        if (group == null) {
            groups.filter { it.actions.isNotEmpty() }.forEach { item ->
                DropdownMenuItem(
                    text = { Text(item.title) },
                    leadingIcon = { Icon(item.icon, null, Modifier.size(20.dp)) },
                    trailingIcon = { Icon(OmarchyHomeIcons.ArrowRight, null, Modifier.size(16.dp)) },
                    onClick = { section = item.title },
                )
            }
            undo?.let { SessionMenuActionRow(it, ::dismiss, OmarchyHomeIcons.Replay) }
            SessionMenuActionRow(SessionMenuAction("Settings", onClick = onSettings), ::dismiss, OmarchyHomeIcons.Settings)
            HorizontalDivider()
            SessionMenuActionRow(SessionMenuAction("Reconnect", onClick = onReconnect), ::dismiss, OmarchyHomeIcons.Refresh)
            SessionMenuActionRow(SessionMenuAction("Disconnect", onClick = onDisconnect), ::dismiss, OmarchyHomeIcons.Close)
        } else {
            DropdownMenuItem(
                text = { Text(group.title, color = MaterialTheme.colorScheme.primary) },
                leadingIcon = { Icon(OmarchyHomeIcons.Back, null, Modifier.size(20.dp)) },
                modifier = Modifier.semantics { stateDescription = "Back to session menu" },
                onClick = { section = null },
            )
            HorizontalDivider()
            group.actions.forEach { SessionMenuActionRow(it, ::dismiss) }
        }
    }
}

@Composable
private fun SessionMenuActionRow(action: SessionMenuAction, onDismiss: () -> Unit, icon: ImageVector? = null) {
    DropdownMenuItem(
        text = {
            Column {
                Text(action.label)
                if (!action.enabled && action.unavailableReason != null) {
                    Text(action.unavailableReason, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        enabled = action.enabled,
        leadingIcon = icon?.let { { Icon(it, null, Modifier.size(20.dp)) } },
        modifier = Modifier.semantics {
            action.selected?.let { selected = it }
            action.unavailableReason?.let { stateDescription = "Unavailable: $it" }
        },
        trailingIcon = {
            if (action.selected == true) Icon(OmarchyHomeIcons.Check, null, Modifier.size(20.dp))
        },
        onClick = {
            onDismiss()
            action.onClick()
        },
    )
}
