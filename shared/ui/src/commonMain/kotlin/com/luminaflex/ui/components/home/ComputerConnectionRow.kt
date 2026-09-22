package com.luminaflex.ui.components.home

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.OmarchyDropdownMenu
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Shared compact connection row; management actions never trigger a connection. */
@Composable
internal fun ComputerConnectionRow(
    title: String,
    subtitle: String,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    status: String? = null,
    onWake: (() -> Unit)? = null,
    editLabel: String = stringResource(Res.string.ux_edit_connection),
    extraActions: @Composable (dismiss: () -> Unit) -> Unit = {},
) {
    var menuOpen by remember { mutableStateOf(false) }
    BoxWithConstraints(
        modifier.fillMaxWidth().border(0.5.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f))
            .heightIn(min = 72.dp)
            .clickable(role = Role.Button, onClick = onConnect)
            .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
    ) {
        val statusLabel = status?.takeIf { it.isNotBlank() }
        val inlineStatus = maxWidth >= 542.dp && LocalDensity.current.fontScale <= 1.3f
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(Icons.Rounded.Computer, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (statusLabel != null && !inlineStatus) {
                    ConnectionStatusLabel(statusLabel)
                }
            }
            if (statusLabel != null && inlineStatus) {
                ConnectionStatusLabel(statusLabel, Modifier.widthIn(max = 160.dp), TextAlign.End)
            }
            Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Rounded.MoreVert, stringResource(Res.string.ux_computer_options_for, title))
                }
                OmarchyDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    extraActions { menuOpen = false }
                    onWake?.let { wake ->
                        DropdownMenuItem(text = { Text(stringResource(Res.string.ux_wake_computer)) }, onClick = {
                            menuOpen = false
                            wake()
                        })
                    }
                    DropdownMenuItem(text = { Text(editLabel) }, onClick = {
                        menuOpen = false
                        onEdit()
                    })
                    DropdownMenuItem(text = { Text(stringResource(Res.string.ux_remove_computer)) }, onClick = {
                        menuOpen = false
                        onRemove()
                    })
                }
            }
        }
    }
}

@Composable
private fun ConnectionStatusLabel(status: String, modifier: Modifier = Modifier, textAlign: TextAlign? = null) {
    Text(
        status,
        modifier = modifier,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = textAlign,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
    )
}
