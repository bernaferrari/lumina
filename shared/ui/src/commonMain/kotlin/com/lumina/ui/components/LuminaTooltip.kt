package com.lumina.ui.components

import com.lumina.ui.theme.LuminaCorners
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Names an icon-only control on hover or long-press: a small square label in the inverse colors. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LuminaTooltip(text: String, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = {
            PlainTooltip(
                shape = LuminaCorners.Control,
                containerColor = MaterialTheme.colorScheme.inverseSurface,
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            ) {
                Text(text, style = MaterialTheme.typography.labelSmall)
            }
        },
        state = rememberTooltipState(),
        modifier = modifier,
        content = content,
    )
}

/**
 * The app's icon-only button: a 48dp target, a [com.lumina.ui.theme.LuminaIconSize.Medium]
 * glyph, and [label] both as the accessibility name and as a tooltip on hover or long-press,
 * so no icon is ever a guess.
 */
@Composable
fun LuminaIconButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    LuminaTooltip(label, modifier) {
        androidx.compose.material3.IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier.size(48.dp),
        ) {
            androidx.compose.material3.Icon(icon, label, Modifier.size(com.lumina.ui.theme.LuminaIconSize.Medium), tint = tint)
        }
    }
}
