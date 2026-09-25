package com.lumina.ui.platform

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.abs

@Composable
actual fun LuminaBackHandler(enabled: Boolean, onBack: () -> Unit) {
    // Back buttons are rendered by each detail screen. The modifier below adds
    // the native edge-swipe affordance without intercepting remote-session input.
}

actual fun Modifier.luminaPlatformBackShortcuts(enabled: Boolean, escapeNavigatesBack: Boolean, onBack: () -> Unit): Modifier {
    if (!enabled || !escapeNavigatesBack) return this
    return composed {
        // Keying the gesture on the callback itself would cancel an in-progress edge
        // swipe whenever the caller recomposes with a fresh lambda. The coroutine is
        // keyed on `enabled` alone and reads the callback's latest value instead.
        val currentOnBack by rememberUpdatedState(onBack)
        Modifier.pointerInput(enabled) {
            val edgeWidth = 28.dp.toPx()
            val triggerDistance = 72.dp.toPx()
            val verticalTolerance = 64.dp.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (down.position.x > edgeWidth) return@awaitEachGesture
                while (true) {
                    val change =
                        awaitPointerEvent().changes.firstOrNull { it.id == down.id }
                            ?: break
                    if (!change.pressed) break
                    val horizontal = change.position.x - down.position.x
                    val vertical = abs(change.position.y - down.position.y)
                    if (horizontal >= triggerDistance && vertical <= verticalTolerance) {
                        change.consume()
                        currentOnBack()
                        break
                    }
                    if (horizontal < -edgeWidth || vertical > verticalTolerance) break
                }
            }
        }
    }
}
