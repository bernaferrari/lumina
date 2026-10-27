package com.lumina.ui.components.home

import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** How ready a computer is, shown as a small dot before its details. */
internal enum class ComputerRowTone { Ready, Attention, Quiet }

/**
 * One computer in the home list. The whole row connects; the trailing options button
 * is the only way to reach management actions, so they never start a connection.
 */
@Composable
internal fun ComputerConnectionRow(
    title: String,
    subtitle: String,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    tone: ComputerRowTone = ComputerRowTone.Quiet,
    badge: String? = null,
    onWake: (() -> Unit)? = null,
    desktopLayout: Boolean = false,
    editLabel: String = stringResource(Res.string.ux_edit_connection),
    icon: ImageVector = OmarchyHomeIcons.Computer,
    extraActions: @Composable (dismiss: () -> Unit) -> Unit = {},
    /** Two-pane Home: the row whose details show beside the list. Its click then selects. */
    selected: Boolean = false,
    clickLabel: String = stringResource(Res.string.connect),
) {
    var menuOpen by remember { mutableStateOf(false) }
    var rowFocused by remember { mutableStateOf(false) }
    val rowInteraction = remember { MutableInteractionSource() }
    val rowHovered by rowInteraction.collectIsHoveredAsState()
    val active = rowHovered || rowFocused || menuOpen || selected
    val intentAlpha by animateFloatAsState(if (desktopLayout && active) 1f else 0f)
    val colors = MaterialTheme.colorScheme
    Box(
        modifier.fillMaxWidth()
            .background(
                when {
                    selected -> colors.primary.copy(alpha = 0.10f)
                    active -> colors.onSurface.copy(alpha = 0.045f)
                    else -> Color.Transparent
                },
            )
            .heightIn(min = if (desktopLayout) 72.dp else 68.dp)
            .onFocusChanged { rowFocused = it.isFocused }
            .hoverable(rowInteraction)
            .clickable(role = Role.Button, onClickLabel = clickLabel, onClick = onConnect)
            .padding(start = if (desktopLayout) 20.dp else 16.dp, end = 6.dp, top = 12.dp, bottom = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                icon,
                null,
                Modifier.size(20.dp),
                tint = if (active) colors.primary else colors.onSurfaceVariant,
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        title,
                        Modifier.weight(1f, fill = false),
                        style = MaterialTheme.typography.titleMedium.copy(
                            fontSize = 15.sp,
                            lineHeight = 20.sp,
                            fontWeight = FontWeight.Medium,
                            letterSpacing = 0.sp,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    badge?.let { ComputerBadge(it) }
                }
                if (subtitle.isNotBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        StatusDot(tone)
                        Text(
                            subtitle,
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (desktopLayout) {
                Row(
                    Modifier.graphicsLayer { alpha = intentAlpha },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        stringResource(Res.string.connect),
                        style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp, letterSpacing = 0.sp),
                        color = colors.primary,
                    )
                    Icon(OmarchyHomeIcons.Forward, null, Modifier.size(14.dp), tint = colors.primary)
                }
            }
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(48.dp)) {
                    Icon(
                        OmarchyHomeIcons.More,
                        stringResource(Res.string.ux_computer_options_for, title),
                        Modifier.size(20.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
                OmarchyDropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    modifier = Modifier.widthIn(min = 240.dp),
                    containerColor = colors.surfaceContainer,
                ) {
                    Text(
                        title,
                        Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 6.dp),
                        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp),
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    extraActions { menuOpen = false }
                    onWake?.let { wake ->
                        ComputerMenuItem(stringResource(Res.string.ux_wake_computer), OmarchyHomeIcons.Power) {
                            menuOpen = false
                            wake()
                        }
                    }
                    ComputerMenuItem(editLabel, OmarchyHomeIcons.Edit) {
                        menuOpen = false
                        onEdit()
                    }
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant.copy(alpha = 0.6f))
                    ComputerMenuItem(stringResource(Res.string.ux_remove_computer), OmarchyHomeIcons.Close, destructive = true) {
                        menuOpen = false
                        onRemove()
                    }
                }
            }
        }
    }
}

@Composable
internal fun ComputerMenuItem(
    label: String,
    icon: ImageVector,
    destructive: Boolean = false,
    trailing: String? = null,
    onClick: () -> Unit,
) {
    val tint = if (destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
    OmarchyDropdownMenuItem(
        text = { Text(label, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, letterSpacing = 0.sp)) },
        leadingIcon = { Icon(icon, null, Modifier.size(18.dp)) },
        trailingIcon = trailing?.let {
            {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        colors = MenuDefaults.itemColors(
            textColor = tint,
            leadingIconColor = if (destructive) tint else MaterialTheme.colorScheme.onSurfaceVariant,
        ),
        onClick = onClick,
    )
}

@Composable
private fun StatusDot(tone: ComputerRowTone) {
    val color = when (tone) {
        ComputerRowTone.Ready -> MaterialTheme.colorScheme.primary
        ComputerRowTone.Attention -> MaterialTheme.colorScheme.tertiary
        ComputerRowTone.Quiet -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }
    Box(Modifier.size(6.dp).background(color, CircleShape))
}

/** A quiet protocol tag, so two entries for the same machine stay distinguishable. */
@Composable
private fun ComputerBadge(label: String) {
    Text(
        label,
        Modifier
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f), MaterialTheme.shapes.extraSmall)
            .padding(horizontal = 6.dp, vertical = 1.dp),
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 14.sp, letterSpacing = 0.4.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
    )
}
