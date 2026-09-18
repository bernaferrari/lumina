package com.luminaflex.ui.components.home

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

// Original 5×7 lettering; no Omarchy logo asset is bundled with Lumina.
private val luminaLetters = listOf(
    listOf(16, 16, 16, 16, 16, 16, 31),
    listOf(17, 17, 17, 17, 17, 17, 14),
    listOf(17, 27, 21, 21, 17, 17, 17),
    listOf(31, 4, 4, 4, 4, 4, 31),
    listOf(17, 25, 25, 21, 19, 19, 17),
    listOf(14, 17, 17, 31, 17, 17, 17),
)

@Composable
internal fun LuminaPixelWordmark(modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onBackground
    Canvas(modifier.semantics { contentDescription = "Lumina" }) {
        val cell = minOf(size.width / 35f, size.height / 7f)
        val left = (size.width - cell * 35f) / 2f
        val top = (size.height - cell * 7f) / 2f
        luminaLetters.forEachIndexed { letter, rows ->
            rows.forEachIndexed { row, bits ->
                for (col in 0..4) {
                    if (bits and (1 shl (4 - col)) != 0) {
                        val color = if (row < 2) lerp(accent, ink, 0.45f) else accent.copy(alpha = 1f - (row - 2) * 0.12f)
                        drawRect(color, Offset(left + (letter * 6 + col) * cell, top + row * cell), Size(cell, cell))
                    }
                }
            }
        }
    }
}
