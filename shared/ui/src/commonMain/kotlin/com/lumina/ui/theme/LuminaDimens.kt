package com.lumina.ui.theme

import androidx.compose.ui.unit.dp

/**
 * Icon sizes. Three steps cover the app:
 * - [Small] 16dp: inline with label-size text, chips, menu trailing glyphs.
 * - [Medium] 20dp: list rows, menu items, toolbar and icon buttons.
 * - [Large] 24dp: headers and prominent controls.
 * - [Hero] 28dp: the single glyph of an empty state, an overlay notice or a large tile.
 * Illustrations and brand marks may be larger; nothing UI-sized is in between.
 */
object LuminaIconSize {
    val Small = 16.dp
    val Medium = 20.dp
    val Large = 24.dp
    val Hero = 28.dp
}
