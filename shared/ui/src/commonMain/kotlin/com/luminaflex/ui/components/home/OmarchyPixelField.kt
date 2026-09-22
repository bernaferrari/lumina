package com.luminaflex.ui.components.home

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import kotlin.math.*

/** Original native pixel field inspired by Omarchy.org. No website code or assets.
 * Input is observed, never consumed: scrolling and nearby controls keep their
 * normal behavior. Only a touch and its short release animate; idle costs no
 * frame loop. Compose's motion-duration scale disables the release animation.
 */
@Composable
internal fun OmarchyPixelField(modifier: Modifier = Modifier, motion: HeroPixelMotion) {
    val accent = MaterialTheme.colorScheme.primary
    Canvas(modifier.clipToBounds()) {
        val step = 9.dp.toPx()
        val radius = minOf(6f * step, size.height * 0.38f, size.width * 0.38f)
        val touch = Offset(
            (motion.pointer.x * size.width).coerceIn(radius, size.width - radius),
            (motion.pointer.y * size.height).coerceIn(radius, size.height - radius),
        )
        val pixel = 4.dp.toPx()
        val columns = (size.width / step).toInt().coerceAtMost(140)
        val rows = (size.height / step).toInt().coerceAtMost(90)
        val e = abs(motion.energy).coerceIn(0f, 1f)
        for (row in 0..rows) {
            for (col in 0..columns) {
                val x = col * step
                val y = row * step
                val nx = x / size.width.coerceAtLeast(1f)
                val ny = y / size.height.coerceAtLeast(1f)
                val noise = ((col * 374761393 + row * 668265263) xor (col * row * 1274126177)).ushr(8) % 1000 / 1000f
                val edge = abs(nx - 0.5f) * 2f
                val terrain = (sin(nx * 11f + ny * 4f) + cos(nx * 5f - ny * 9f)) * 0.08f
                val density = (0.07f + edge.pow(3) * 0.28f + ny.pow(4) * 0.3f + terrain).coerceIn(0.02f, 0.7f)
                val distance = (Offset(x, y) - touch).getDistance()
                val wake = (1f - distance / (radius + (1f - e) * minOf(9f * step, size.height * 0.1f))).coerceAtLeast(0f) * e
                if (noise < density || wake > 0.12f) {
                    val alpha = (0.08f + noise * 0.16f + wake * 0.20f).coerceIn(0f, 0.34f)
                    drawRect(accent.copy(alpha = alpha), Offset(x, y), Size(pixel, pixel))
                }
            }
        }
    }
}
