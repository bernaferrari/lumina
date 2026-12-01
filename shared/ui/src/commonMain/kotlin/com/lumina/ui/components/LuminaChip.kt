package com.lumina.ui.components

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ChipShape = LuminaCorners.Control

/**
 * A square, outlined choice. Selected chips take the accent for border, tint, and text,
 * like the active workspace in Omarchy's bar. Use [role] RadioButton when exactly one of
 * a group is chosen, Checkbox when several can be.
 */
@Composable
fun LuminaChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: ImageVector? = null,
    role: Role = Role.RadioButton,
) {
    val colors = MaterialTheme.colorScheme
    val content by animateColorAsState(
        when {
            !enabled && !selected -> colors.onSurface.copy(alpha = 0.38f)
            selected -> colors.primary
            else -> colors.onSurface
        },
        tween(140),
    )
    val border by animateColorAsState(if (selected) colors.primary else colors.outlineVariant, tween(140))
    val interaction = remember { MutableInteractionSource() }
    Row(
        // The chip reads 36dp tall, but a fingertip gets the full 48dp around it; the ripple
        // stays on the visible chip.
        modifier
            .selectable(selected, interaction, indication = null, enabled = enabled, role = role, onClick = onClick)
            .minimumInteractiveComponentSize()
            .heightIn(min = 36.dp).widthIn(min = 36.dp).clip(ChipShape)
            .background(if (selected) colors.primary.copy(alpha = 0.12f) else colors.surfaceContainer)
            .border(1.dp, border, ChipShape)
            .indication(interaction, LocalIndication.current)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leadingIcon?.let { Icon(it, null, Modifier.size(LuminaIconSize.Small), tint = content) }
        Text(label, color = content, style = chipTextStyle(), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A key on the remote keyboard: sends [label] (or the key it names) each time it's pressed. */
@Composable
fun LuminaKeyCap(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    spokenLabel: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    // A fingertip needs the full 48dp; a pointer is fine with a tighter, denser row.
    val minKey = if (com.lumina.ui.platform.prefersOnScreenKeyboard) 48.dp else 40.dp
    Row(
        modifier.heightIn(min = minKey).widthIn(min = minKey).clip(ChipShape)
            .background(colors.surfaceContainerHigh)
            .border(1.dp, colors.outlineVariant, ChipShape)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = spokenLabel ?: label, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tint = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.38f)
        icon?.let { Icon(it, null, Modifier.size(LuminaIconSize.Small), tint = tint) }
        Text(
            label,
            modifier = if (spokenLabel != null) Modifier.semantics { contentDescription = spokenLabel } else Modifier,
            color = tint,
            style = chipTextStyle(),
            maxLines = 1,
        )
    }
}

@Composable
private fun chipTextStyle() = MaterialTheme.typography.labelMedium
