package com.luminaflex.ui.components.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Shared gesture energy and normalized location for both layers of the brand header. */
internal class HeroPixelMotion(private val scope: CoroutineScope, private val motionScale: MotionDurationScale?) {
    private val deflection = Animatable(0f)
    private var motionJob: Job? = null
    var pointer by mutableStateOf(Offset.Zero)
        private set
    val enabled: Boolean get() = (motionScale?.scaleFactor ?: 1f) > 0f
    val energy: Float get() = if (enabled) deflection.value else 0f

    fun press(position: Offset) {
        if (!enabled) return
        pointer = position
        motionJob?.cancel()
        motionJob = scope.launch { deflection.snapTo(1f) }
    }

    fun move(position: Offset) {
        if (enabled) pointer = position
    }

    fun release() {
        motionJob?.cancel()
        motionJob = scope.launch {
            if (enabled) {
                deflection.animateTo(0f, spring(dampingRatio = 0.55f, stiffness = 700f, visibilityThreshold = 0.005f))
            } else {
                deflection.snapTo(0f)
            }
        }
    }
}

@Composable
internal fun rememberHeroPixelMotion(): HeroPixelMotion {
    val scope = rememberCoroutineScope()
    val scale = scope.coroutineContext[MotionDurationScale]
    return remember(scope, scale) { HeroPixelMotion(scope, scale) }
}

/** Observe a non-control region without consuming the parent's scroll gesture. */
internal fun Modifier.heroPixelMotion(motion: HeroPixelMotion): Modifier = pointerInput(motion) {
    fun normalized(position: Offset) = Offset(
        (position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f),
        (position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f),
    )
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        motion.press(normalized(down.position))
        try {
            do {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
                if (change != null) motion.move(normalized(change.position))
                val pressed = change?.pressed == true
            } while (pressed)
        } finally {
            motion.release()
        }
    }
}
