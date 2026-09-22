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
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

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
internal fun LuminaPixelWordmark(modifier: Modifier = Modifier, motion: HeroPixelMotion? = null) {
    val accent = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onBackground
    val sharedMotion = motion ?: rememberHeroPixelMotion()
    val input = if (motion == null) Modifier.heroPixelMotion(sharedMotion) else Modifier
    Canvas(modifier.then(input).semantics { contentDescription = "Lumina" }) {
        val cell = minOf(size.width / 35f, size.height / 7f)
        val left = (size.width - cell * 35f) / 2f
        val top = (size.height - cell * 7f) / 2f
        luminaLetters.forEachIndexed { letter, rows ->
            rows.forEachIndexed { row, bits ->
                for (col in 0..4) {
                    if (bits and (1 shl (4 - col)) != 0) {
                        val color = if (row < 2) lerp(accent, ink, 0.45f) else accent.copy(alpha = 1f - (row - 2) * 0.12f)
                        val x = left + (letter * 6 + col) * cell
                        val y = top + row * cell
                        val pointerX = (sharedMotion.pointer.x * size.width).coerceIn(left + cell / 2f, left + cell * 34.5f)
                        val distance = (x + cell / 2f - pointerX) / cell
                        val strength = sharedMotion.energy
                        val ripple = sin(distance * 0.7f + row * 0.35f) * exp(-abs(distance) / 9f)
                        val shift = ripple * strength.coerceIn(-1f, 1f) * minOf(cell * 0.28f, 3.dp.toPx())
                        drawRect(color, Offset(x + shift * 0.25f, y + shift), Size(cell, cell))
                    }
                }
            }
        }
    }
}
