package com.lumina.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/**
 * Lumina's whole corner scale. Omarchy panes are crisp, so there are only two radii:
 *
 * - [Control]: 2dp. Chips, key caps, tooltips, list highlights, small badges.
 * - [Pane]: 4dp. Cards, rows, fields, buttons, menus, dialogs, previews.
 *
 * Bottom sheets are the one exception: they keep the platform's own top corners and handle
 * (`luminaSheetShape()`), so a phone sheet feels like the phone's. Everything drawn inside a
 * sheet still uses this scale. Circles stay [androidx.compose.foundation.shape.CircleShape].
 * Never write `RoundedCornerShape(n.dp)` in a component; pick one of these.
 */
object LuminaCorners {
    val Control = RoundedCornerShape(2.dp)
    val Pane = RoundedCornerShape(4.dp)
    val None = RoundedCornerShape(0.dp)
    val PaneTop = RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)
    val PaneBottom = RoundedCornerShape(bottomStart = 4.dp, bottomEnd = 4.dp)
}

internal val LuminaExpressiveShapes =
    Shapes(
        extraSmall = LuminaCorners.None,
        small = LuminaCorners.Control,
        medium = LuminaCorners.Control,
        large = LuminaCorners.Pane,
        extraLarge = LuminaCorners.Pane,
    )
