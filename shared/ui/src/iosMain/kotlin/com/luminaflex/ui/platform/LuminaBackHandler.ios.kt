package com.luminaflex.ui.platform

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
    return pointerInput(enabled, onBack) {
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
                    onBack()
                    break
                }
                if (horizontal < -edgeWidth || vertical > verticalTolerance) break
            }
        }
    }
}
