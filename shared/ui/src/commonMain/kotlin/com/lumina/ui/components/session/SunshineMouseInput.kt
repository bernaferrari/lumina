package com.lumina.ui.components.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalWindowInfo

/** Physical pointers use the visible image coordinates, regardless of touch preference. */
internal fun Modifier.sunshineMouseInput(
    display: Size,
    video: Size,
    transform: SunshineViewportTransform,
    onInput: (SunshineGestureEvent) -> Unit,
): Modifier = composed {
    val currentTransform by rememberUpdatedState(transform)
    val emit by rememberUpdatedState(onInput)
    val focused = LocalWindowInfo.current.isWindowFocused
    pointerInput(display, video, focused) {
        val held = mutableSetOf<Int>()
        fun release() {
            held.toList().forEach { emit(SunshineGestureEvent.Button(it, false)) }
            held.clear()
        }
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val pointer = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                    if (event.type == PointerEventType.Exit || pointer.isConsumed) {
                        release()
                        continue
                    }
                    // A direct press can activate an unfocused window. Do not
                    // lose that click while focus propagation catches up; its
                    // matching release must drain even if focus stays delayed.
                    // Background hover/scroll still cannot steer the host.
                    if (!focused && held.isEmpty() && event.type != PointerEventType.Press) continue
                    val position = SunshineViewportMath.mapToNormalized(pointer.position, display, video, currentTransform)
                    if (position != null) emit(SunshineGestureEvent.MoveAbsolute(position.x, position.y))
                    val pressed = setOfNotNull(
                        0.takeIf { event.buttons.isPrimaryPressed },
                        1.takeIf { event.buttons.isSecondaryPressed },
                        2.takeIf { event.buttons.isTertiaryPressed },
                    )
                    (held - pressed).forEach {
                        emit(SunshineGestureEvent.Button(it, false))
                        held.remove(it)
                    }
                    if (position != null && event.type == PointerEventType.Press) {
                        (pressed - held).forEach {
                            emit(SunshineGestureEvent.Button(it, true))
                            held.add(it)
                        }
                    }
                    if (position != null && event.type == PointerEventType.Scroll) {
                        val delta = pointer.scrollDelta
                        if (delta.x.isFinite() && delta.y.isFinite() && (delta.x != 0f || delta.y != 0f)) {
                            // Compose positive Y means down; Sunshine wheel positive Y means up.
                            emit(SunshineGestureEvent.Scroll(delta.x, -delta.y))
                        }
                    }
                    if (position != null || held.isNotEmpty()) pointer.consume()
                }
            }
        } finally {
            release()
        }
    }
}
