package com.lumina.ui.components.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import kotlin.math.min

/** Physical mouse hover uses image coordinates independently of the touch preference. */
internal fun Modifier.sessionVideoMouseHover(
    frameWidth: Int,
    frameHeight: Int,
    enabled: Boolean,
    onMove: (Float, Float) -> Unit,
): Modifier = composed {
    val emit by rememberUpdatedState(onMove)
    val focused = LocalWindowInfo.current.isWindowFocused
    pointerInput(frameWidth, frameHeight, enabled, focused) {
        if (!enabled || !focused || frameWidth <= 0 || frameHeight <= 0) return@pointerInput
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                if (event.type != PointerEventType.Move && event.type != PointerEventType.Enter) continue
                val pointer = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                if (pointer.isConsumed || pointer.pressed) continue
                val scale = min(size.width.toFloat() / frameWidth, size.height.toFloat() / frameHeight)
                if (scale <= 0f) continue
                val imageWidth = frameWidth * scale
                val imageHeight = frameHeight * scale
                val x = (pointer.position.x - (size.width - imageWidth) / 2f) / imageWidth
                val y = (pointer.position.y - (size.height - imageHeight) / 2f) / imageHeight
                if (!x.isFinite() || !y.isFinite() || x !in 0f..1f || y !in 0f..1f) continue
                emit(x, y)
            }
        }
    }
}
