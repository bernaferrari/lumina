package com.luminaflex.ui.components.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
internal fun LuminaPixelWordmark(modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onBackground
    val scope = rememberCoroutineScope()
    val motionScale = scope.coroutineContext[MotionDurationScale]
    val deflection = remember { Animatable(0f) }
    var pointer by remember { mutableStateOf(Offset.Zero) }
    var motionJob by remember { mutableStateOf<Job?>(null) }
    Canvas(
        modifier.semantics { contentDescription = "Lumina" }.pointerInput(motionScale) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val motionAllowed = (motionScale?.scaleFactor ?: 1f) > 0f
                if (motionAllowed) {
                    pointer = down.position
                    motionJob?.cancel()
                    motionJob = scope.launch { deflection.snapTo(1f) }
                }
                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    if (motionAllowed && change != null) pointer = change.position
                    val pressed = change?.pressed == true
                } while (pressed)
                if (motionAllowed) {
                    motionJob?.cancel()
                    motionJob = scope.launch {
                        deflection.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 700f, visibilityThreshold = 0.005f))
                    }
                }
                // Observe only: touch scrolling and parent gestures retain the entire event.
            }
        },
    ) {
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
                        val distance = (x + cell / 2f - pointer.x) / cell
                        val strength = if ((motionScale?.scaleFactor ?: 1f) > 0f) deflection.value else 0f
                        val ripple = sin(distance * 0.7f + row * 0.35f) * exp(-abs(distance) / 9f)
                        val shift = ripple * strength.coerceIn(-1f, 1f) * minOf(cell * 0.28f, 3.dp.toPx())
                        drawRect(color, Offset(x + shift * 0.25f, y + shift), Size(cell, cell))
                    }
                }
            }
        }
    }
}
