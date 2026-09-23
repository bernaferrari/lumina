package com.luminaflex.ui.components.home

import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    desktopLayout: Boolean = false,
    groupedDesktopRow: Boolean = false,
    editLabel: String = stringResource(Res.string.ux_edit_connection),
    extraActions: @Composable (dismiss: () -> Unit) -> Unit = {},
) {
    var menuOpen by remember { mutableStateOf(false) }
    var rowFocused by remember { mutableStateOf(false) }
    val rowInteraction = remember { MutableInteractionSource() }
    val rowHovered by rowInteraction.collectIsHoveredAsState()
    val showConnect = !desktopLayout || rowHovered || rowFocused
    Box(
        modifier.fillMaxWidth()
            .then(
                if (groupedDesktopRow) Modifier.background(
                    if (rowHovered || rowFocused) MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.3f)
                    else androidx.compose.ui.graphics.Color.Transparent,
                )
                else Modifier.background(
                    if (desktopLayout) MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.42f)
                    else MaterialTheme.colorScheme.surface.copy(alpha = 0.12f),
                ).border(
                    0.5.dp,
                    if (desktopLayout) MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f)
                    else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f),
                ),
            ).heightIn(min = if (desktopLayout) 80.dp else 72.dp)
            .onFocusChanged { rowFocused = it.isFocused }
            .hoverable(rowInteraction)
            .clickable(role = Role.Button, onClick = onConnect)
            .padding(
                start = if (desktopLayout) 20.dp else 14.dp,
                end = if (desktopLayout) 10.dp else 4.dp,
                top = if (desktopLayout) 14.dp else 10.dp,
                bottom = if (desktopLayout) 14.dp else 10.dp,
            ),
    ) {
        val statusLabel = status?.takeIf { it.isNotBlank() }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (desktopLayout) {
                Box(
                    Modifier.size(38.dp)
                        .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.38f), MaterialTheme.shapes.small)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f), MaterialTheme.shapes.small),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(OmarchyHomeIcons.Computer, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                }
            } else {
                Icon(
                    OmarchyHomeIcons.Computer,
                    null,
                    Modifier.size(if (desktopLayout) 25.dp else 22.dp),
                    tint = if (groupedDesktopRow && !rowHovered) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    title,
                    style = if (groupedDesktopRow) MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, letterSpacing = 0.sp)
                    else MaterialTheme.typography.titleMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        style = if (groupedDesktopRow) MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, letterSpacing = 0.sp)
                        else MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (statusLabel != null) {
                    ConnectionStatusLabel(statusLabel)
                }
            }
            Text(
                if (desktopLayout) "${stringResource(Res.string.connect)} →" else stringResource(Res.string.connect),
                style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp),
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.graphicsLayer { alpha = if (showConnect) 1f else 0f },
            )
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(48.dp)) {
                    Icon(OmarchyHomeIcons.More, stringResource(Res.string.ux_computer_options_for, title))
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
