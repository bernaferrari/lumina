package com.lumina.ui.components.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import kotlin.math.min

/** Physical mouse buttons and motion use image coordinates, independent of touch gestures. */
internal fun Modifier.sessionVideoMouseInput(
    frameWidth: Int,
    frameHeight: Int,
    enabled: Boolean,
    onMove: (Float, Float) -> Unit,
    onDragStart: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onRightClick: (Float, Float) -> Unit,
    onPointerMove: (Float, Float, Boolean) -> Unit,
): Modifier = composed {
    val move by rememberUpdatedState(onMove)
    val press by rememberUpdatedState(onDragStart)
    val release by rememberUpdatedState(onDragEnd)
    val rightClick by rememberUpdatedState(onRightClick)
    val collaborator by rememberUpdatedState(onPointerMove)
    val focused = LocalWindowInfo.current.isWindowFocused
    pointerInput(frameWidth, frameHeight, enabled, focused) {
        if (!enabled || frameWidth <= 0 || frameHeight <= 0) return@pointerInput
        var held = false
        var lastPosition: Pair<Float, Float>? = null
        fun releaseHeldButton() {
            if (held) {
                held = false
                release()
                collaborator(0f, 0f, false)
            }
        }
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val pointer = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                    // Process the leaf before decorative ancestors see Main.
                    // Local overlays are excluded by hit testing; consumed leaf
                    // input still cancels an active button.
                    if (pointer.isConsumed) {
                        if (event.type != PointerEventType.Scroll) releaseHeldButton()
                        continue
                    }
                    // A press may focus the window. Always drain its matching
                    // release; background hover alone must never steer the host.
                    if (!focused && !held && event.type != PointerEventType.Press) continue
                    val scale = min(size.width.toFloat() / frameWidth, size.height.toFloat() / frameHeight)
                    if (scale <= 0f) continue
                    val imageWidth = frameWidth * scale
                    val imageHeight = frameHeight * scale
                    val x = (pointer.position.x - (size.width - imageWidth) / 2f) / imageWidth
                    val y = (pointer.position.y - (size.height - imageHeight) / 2f) / imageHeight
                    val inside = x.isFinite() && y.isFinite() && x in 0f..1f && y in 0f..1f
                    val position = if (inside || held && x.isFinite() && y.isFinite()) x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f) else null
                    if (event.type == PointerEventType.Press && position != null) {
                        when {
                            event.buttons.isSecondaryPressed -> {
                                lastPosition = position
                                rightClick(position.first, position.second)
                            }
                            event.buttons.isPrimaryPressed && !held -> {
                                held = true
                                lastPosition = position
                                collaborator(position.first, position.second, true)
                                press(position.first, position.second)
                            }
                        }
                        pointer.consume()
                    } else if (held) {
                        // Release carries the final position even when an event
                        // pump coalesces every intermediate drag motion.
                        if (position != null && position != lastPosition) {
                            lastPosition = position
                            collaborator(position.first, position.second, true)
                            move(position.first, position.second)
                        }
                        if (!event.buttons.isPrimaryPressed) releaseHeldButton()
                        if (event.type != PointerEventType.Scroll) pointer.consume()
                    } else if (position != null &&
                        (event.type == PointerEventType.Move || event.type == PointerEventType.Enter) &&
                        !pointer.pressed &&
                        position != lastPosition
                    ) {
                        lastPosition = position
                        move(position.first, position.second)
                    }
                }
            }
        } finally {
            releaseHeldButton()
        }
    }
}
