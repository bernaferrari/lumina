package com.lumina.ui.components.session

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import com.lumina.ui.platform.isPhysicalMouseEnter
import kotlin.math.min

/** Physical mouse buttons and motion use image coordinates, independent of touch gestures. */
internal fun Modifier.sessionVideoMouseInput(
    frameWidth: Int,
    frameHeight: Int,
    enabled: Boolean,
    onMove: (Float, Float) -> Unit,
    onButtonDown: (Float, Float, Int) -> Unit,
    onButtonUp: (Int) -> Unit,
    onPointerMove: (Float, Float, Boolean) -> Unit,
): Modifier = composed {
    val move by rememberUpdatedState(onMove)
    val press by rememberUpdatedState(onButtonDown)
    val release by rememberUpdatedState(onButtonUp)
    val collaborator by rememberUpdatedState(onPointerMove)
    val focused by rememberUpdatedState(LocalWindowInfo.current.isWindowFocused)
    val held = remember { linkedSetOf<Int>() }
    fun releaseHeldButtons() {
        val released = held.toList()
        held.clear()
        released.forEach { release(it) }
        if (released.isNotEmpty()) collaborator(0f, 0f, false)
    }
    // Gaining focus belongs to the press that activated the window. Only
    // losing focus ends ownership; restarting on either change cut that drag short.
    LaunchedEffect(focused) { if (!focused) releaseHeldButtons() }
    pointerInput(frameWidth, frameHeight, enabled) {
        if (!enabled || frameWidth <= 0 || frameHeight <= 0) return@pointerInput
        var lastPosition: Pair<Float, Float>? = null
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Main)
                    val pointer = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                    // Process the leaf before decorative ancestors see Main.
                    // Local overlays are excluded by hit testing; consumed leaf
                    // input still cancels an active button.
                    if (pointer.isConsumed) {
                        if (event.type != PointerEventType.Scroll) releaseHeldButtons()
                        continue
                    }
                    // A press may focus the window. Always drain its matching
                    // release; background hover alone must never steer the host.
                    if (!focused && held.isEmpty() && event.type != PointerEventType.Press) continue
                    val scale = min(size.width.toFloat() / frameWidth, size.height.toFloat() / frameHeight)
                    if (scale <= 0f) continue
                    val imageWidth = frameWidth * scale
                    val imageHeight = frameHeight * scale
                    val x = (pointer.position.x - (size.width - imageWidth) / 2f) / imageWidth
                    val y = (pointer.position.y - (size.height - imageHeight) / 2f) / imageHeight
                    val inside = x.isFinite() && y.isFinite() && x in 0f..1f && y in 0f..1f
                    val position = if (inside ||
                        held.isNotEmpty() &&
                        x.isFinite() &&
                        y.isFinite()
                    ) {
                        x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
                    } else {
                        null
                    }
                    val pressed = setOfNotNull(
                        0.takeIf { event.buttons.isPrimaryPressed },
                        1.takeIf { event.buttons.isSecondaryPressed },
                        2.takeIf { event.buttons.isTertiaryPressed },
                    )
                    if (held.isNotEmpty()) {
                        // Release carries the final position even when an event
                        // pump coalesces every intermediate drag motion.
                        if (position != null && position != lastPosition) {
                            lastPosition = position
                            collaborator(position.first, position.second, true)
                            move(position.first, position.second)
                        }
                        (held - pressed).forEach {
                            held.remove(it)
                            release(it)
                        }
                        if (held.isEmpty()) collaborator(0f, 0f, false)
                        if (event.type != PointerEventType.Scroll) pointer.consume()
                    }
                    if (event.type == PointerEventType.Press && position != null) {
                        (pressed - held).forEach {
                            held.add(it)
                            lastPosition = position
                            collaborator(position.first, position.second, true)
                            press(position.first, position.second, it)
                        }
                        pointer.consume()
                    } else if (held.isEmpty() &&
                        position != null &&
                        // Closing a local dialog synthesizes Enter beneath the
                        // stationary pointer. Only physical motion steers the host.
                        (
                            event.type == PointerEventType.Move ||
                                event.type == PointerEventType.Enter &&
                                isPhysicalMouseEnter(event)
                            ) &&
                        !pointer.pressed &&
                        position != lastPosition
                    ) {
                        lastPosition = position
                        move(position.first, position.second)
                    }
                }
            }
        } finally {
            releaseHeldButtons()
        }
    }
}
