package com.luminaflex.ui.components.home

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import kotlin.math.floor
import kotlin.math.roundToInt

// Original 5×7 lettering; no Omarchy logo asset is bundled with Lumina.
private val luminaLetters = listOf(
    listOf(16, 16, 16, 16, 16, 16, 31),
    listOf(17, 17, 17, 17, 17, 17, 14),
    listOf(17, 27, 21, 21, 17, 17, 17),
    listOf(31, 4, 4, 4, 4, 4, 31),
    listOf(17, 25, 25, 21, 19, 19, 17),
    listOf(14, 17, 17, 31, 17, 17, 17),
)

/** The LUMINA pixel wordmark: whole-pixel cells in one accent, like a terminal font. */
@Composable
internal fun LuminaPixelWordmark(modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    Canvas(modifier.semantics { contentDescription = "Lumina" }) {
        // Snap cells to whole pixels so the letters stay crisp at every size.
        val cell = minOf(size.width / 35f, size.height / 7f).roundToInt().coerceAtLeast(1).toFloat()
        val left = floor((size.width - cell * 35f) / 2f)
        val top = floor((size.height - cell * 7f) / 2f)
        luminaLetters.forEachIndexed { letter, rows ->
            rows.forEachIndexed { row, bits ->
                for (col in 0..4) {
                    if (bits and (1 shl (4 - col)) != 0) {
                        drawRect(color, Offset(left + (letter * 6 + col) * cell, top + row * cell), Size(cell, cell))
                    }
                }
            }
        }
    }
}
