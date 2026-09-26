package com.lumina.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.security.ObserveAppBackground
import kotlinx.coroutines.flow.first
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/** Pointer activity the pixel field reacts to: a hover glow and expanding click ripples. */
@Stable
internal class PixelFieldInput {
    var hover by mutableStateOf<Offset?>(null)
        internal set
    internal var lastActivity by mutableFloatStateOf(-10f)
    internal val ripples = mutableStateListOf<Pair<Offset, Float>>()
    internal var clock = 0f

    /** Bumped on every observed pointer event; the frame loop sleeps at rest until it moves. */
    internal var activityTick by mutableIntStateOf(0)
}

/**
 * Observes pointers over [input]'s area without consuming them: content underneath keeps
 * every click, scroll, and hover. Put it on the container that also holds the content.
 */
internal fun Modifier.pixelFieldInput(input: PixelFieldInput): Modifier = pointerInput(input) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val position = event.changes.firstOrNull()?.position ?: continue
            when (event.type) {
                PointerEventType.Move, PointerEventType.Enter -> {
                    input.hover = position
                    input.lastActivity = input.clock
                    input.activityTick++
                }
                PointerEventType.Press -> {
                    input.hover = position
                    input.lastActivity = input.clock
                    input.activityTick++
                    input.ripples.add(position to input.clock)
                    if (input.ripples.size > 6) input.ripples.removeAt(0)
                }
                PointerEventType.Exit -> input.hover = null
                else -> Unit
            }
        }
    }
}

/**
 * A field of square pixels in the theme accent, after omarchy.org's background (drawn
 * natively; no website code or assets). Pixels gather at the edges and the bottom and
 * thin out behind the content in the middle. At rest the field is stationary — no idle
 * animation loop runs; the pointer lights up nearby pixels and a click sends out a
 * ripple, animating at full frame rate only while that motion lasts. It pauses entirely
 * while the surface is backgrounded and renders a static image under reduced motion.
 */
@Composable
internal fun OmarchyPixelField(
    modifier: Modifier = Modifier,
    input: PixelFieldInput = remember { PixelFieldInput() },
    animate: Boolean = true,
) {
    val accent = MaterialTheme.colorScheme.primary
    var time by remember { mutableFloatStateOf(0f) }
    var backgrounded by remember { mutableStateOf(false) }
    ObserveAppBackground(
        onBackground = { backgrounded = true },
        onForeground = { backgrounded = false },
    )
    val animating = animate && !backgrounded && !reducedMotionRequested()
    if (animating) {
        LaunchedEffect(input) {
            // Ripples born in a previous animated stretch are stale once the clock restarts.
            input.ripples.clear()
            val start = withFrameMillis { it }
            var seenTick = input.activityTick
            while (true) {
                val idle = input.clock - input.lastActivity
                if (input.ripples.isEmpty() && idle !in 0f..0.6f) {
                    // Rest: request no frames; wake on the next pointer event.
                    seenTick = snapshotFlow { input.activityTick }.first { it != seenTick }
                    continue
                }
                withFrameMillis {
                    time = (it - start) / 1000f
                    input.clock = time
                }
                input.ripples.removeAll { time - it.second > RIPPLE_LIFETIME }
            }
        }
    }
    Canvas(modifier.clipToBounds()) {
        val step = 16.dp.toPx()
        val pixel = 7.dp.toPx()
        val glowRadius = 140.dp.toPx()
        val rippleSpeed = 520.dp.toPx()
        val rippleWidth = 34.dp.toPx()
        val hover = input.hover
        val columns = (size.width / step).toInt() + 1
        val rows = (size.height / step).toInt() + 1
        for (row in 0..rows) {
            for (col in 0..columns) {
                val x = col * step
                val y = row * step
                val nx = col / columns.toFloat()
                val ny = row / rows.toFloat()
                val noise = hash(col, row)
                // Dense at the sides and bottom, nearly empty in the centre column of content.
                val edge = (abs(nx - 0.5f) * 2f).pow(3)
                val bottom = ny.pow(5)
                val density = (0.015f + edge * 0.34f + bottom * 0.26f).coerceAtMost(0.6f)

                var boost = 0f
                if (hover != null) {
                    val d = (Offset(x, y) - hover).getDistance()
                    if (d < glowRadius) boost += (1f - d / glowRadius).pow(2) * 0.55f
                }
                if (animating) {
                    for ((origin, born) in input.ripples) {
                        val age = time - born
                        if (age < 0f) continue
                        val d = (Offset(x, y) - origin).getDistance()
                        val ring = (d - age * rippleSpeed) / rippleWidth
                        boost += exp(-ring * ring) * (1f - age / RIPPLE_LIFETIME).coerceAtLeast(0f) * 0.7f
                    }
                }
                if (noise >= density + boost * 0.7f) continue

                val phase = hash(row + 7919, col + 104729) * 2f * PI.toFloat()
                val twinkle = 0.55f + 0.45f * sin(time * (0.35f + noise * 0.9f) + phase)
                val spark = if (hash(col * 31, row * 17) < 0.012f) 0.22f * (0.5f + 0.5f * sin(time * 1.3f + phase)) else 0f
                val alpha = ((0.08f + noise * 0.28f) * twinkle + spark + boost * 0.5f).coerceIn(0f, 0.75f)
                drawRect(accent.copy(alpha = alpha), Offset(x, y), Size(pixel, pixel))
            }
        }
    }
}

private const val RIPPLE_LIFETIME = 1.4f

/** Stable pseudo-random value in [0, 1) for a grid cell. */
private fun hash(x: Int, y: Int): Float {
    var h = x * 374761393 + y * 668265263
    h = (h xor (h ushr 13)) * 1274126177
    return ((h xor (h ushr 16)) ushr 8) % 1000 / 1000f
}
