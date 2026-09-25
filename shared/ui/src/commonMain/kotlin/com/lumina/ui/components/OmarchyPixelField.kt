package com.lumina.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sin

/**
 * A field of square pixels in the theme accent, after omarchy.org's background (drawn
 * natively; no website code or assets). Pixels gather at the edges and the bottom and
 * thin out behind the content in the middle. A slow twinkle runs at about ten frames a
 * second, so the page feels alive without costing a render loop.
 */
@Composable
internal fun OmarchyPixelField(modifier: Modifier = Modifier, animate: Boolean = true) {
    val accent = MaterialTheme.colorScheme.primary
    var time by remember { mutableFloatStateOf(0f) }
    if (animate) {
        LaunchedEffect(Unit) {
            val start = withFrameMillis { it }
            while (true) {
                withFrameMillis { time = (it - start) / 1000f }
                delay(100)
            }
        }
    }
    Canvas(modifier.clipToBounds()) {
        val step = 16.dp.toPx()
        val pixel = 7.dp.toPx()
        val columns = (size.width / step).toInt() + 1
        val rows = (size.height / step).toInt() + 1
        for (row in 0..rows) {
            for (col in 0..columns) {
                val nx = col / columns.toFloat()
                val ny = row / rows.toFloat()
                val noise = hash(col, row)
                // Dense at the sides and bottom, nearly empty in the centre column of content.
                val edge = (abs(nx - 0.5f) * 2f).pow(3)
                val bottom = ny.pow(5)
                val density = (0.015f + edge * 0.34f + bottom * 0.26f).coerceAtMost(0.6f)
                if (noise >= density) continue
                val phase = hash(row + 7919, col + 104729) * 2f * PI.toFloat()
                val twinkle = 0.55f + 0.45f * sin(time * (0.35f + noise * 0.9f) + phase)
                val spark = if (hash(col * 31, row * 17) < 0.012f) 0.22f * (0.5f + 0.5f * sin(time * 1.3f + phase)) else 0f
                val alpha = ((0.08f + noise * 0.28f) * twinkle + spark).coerceIn(0f, 0.5f)
                drawRect(accent.copy(alpha = alpha), Offset(col * step, row * step), Size(pixel, pixel))
            }
        }
    }
}

/** Stable pseudo-random value in [0, 1) for a grid cell. */
private fun hash(x: Int, y: Int): Float {
    var h = x * 374761393 + y * 668265263
    h = (h xor (h ushr 13)) * 1274126177
    return ((h xor (h ushr 16)) ushr 8) % 1000 / 1000f
}
