package com.lumina.ui.components.session

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalWindowInfo
import com.lumina.ui.platform.isPhysicalMouseEnter

/** Physical pointers use the visible image coordinates, regardless of touch preference. */
internal fun Modifier.sunshineMouseInput(
    display: Size,
    video: Size,
    transform: SunshineViewportTransform,
    onInput: (SunshineGestureEvent) -> Unit,
): Modifier = composed {
    val currentTransform by rememberUpdatedState(transform)
    val emit by rememberUpdatedState(onInput)
    val focused by rememberUpdatedState(LocalWindowInfo.current.isWindowFocused)
    val held = remember { linkedSetOf<Int>() }
    fun release() {
        val released = held.toList()
        held.clear()
        released.forEach { emit(SunshineGestureEvent.Button(it, false)) }
    }
    LaunchedEffect(focused) { if (!focused) release() }
    pointerInput(display, video) {
        var lastPosition: Offset? = null
        try {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    val pointer = event.changes.firstOrNull { it.type == PointerType.Mouse } ?: continue
                    if (event.type == PointerEventType.Exit || pointer.isConsumed) {
                        if (event.type == PointerEventType.Exit) lastPosition = null
                        release()
                        continue
                    }
                    // A direct press can activate an unfocused window. Do not
                    // lose that click while focus propagation catches up; its
                    // matching release must drain even if focus stays delayed.
                    // Background hover/scroll still cannot steer the host.
                    if (!focused && held.isEmpty() && event.type != PointerEventType.Press) continue
                    val position = SunshineViewportMath.mapToNormalized(pointer.position, display, video, currentTransform)
                    val pressed = setOfNotNull(
                        0.takeIf { event.buttons.isPrimaryPressed },
                        1.takeIf { event.buttons.isSecondaryPressed },
                        2.takeIf { event.buttons.isTertiaryPressed },
                    )
                    if (held.isNotEmpty()) {
                        if (position != null && position != lastPosition) {
                            lastPosition = position
                            emit(SunshineGestureEvent.MoveAbsolute(position.x, position.y))
                        }
                        (held - pressed).forEach {
                            emit(SunshineGestureEvent.Button(it, false))
                            held.remove(it)
                        }
                    }
                    if (position != null && event.type == PointerEventType.Press) {
                        if (position != lastPosition) {
                            lastPosition = position
                            emit(SunshineGestureEvent.MoveAbsolute(position.x, position.y))
                        }
                        (pressed - held).forEach {
                            emit(SunshineGestureEvent.Button(it, true))
                            held.add(it)
                        }
                    } else if (position != null && event.type == PointerEventType.Scroll) {
                        val delta = pointer.scrollDelta
                        if (delta.x.isFinite() && delta.y.isFinite() && (delta.x != 0f || delta.y != 0f)) {
                            if (position != lastPosition) {
                                lastPosition = position
                                emit(SunshineGestureEvent.MoveAbsolute(position.x, position.y))
                            }
                            // Compose positive Y means down; Sunshine wheel positive Y means up.
                            emit(SunshineGestureEvent.Scroll(delta.x, -delta.y))
                        }
                    } else if (held.isEmpty() &&
                        position != null &&
                        // Closing a local overlay synthesizes Enter/Move beneath the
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
                        emit(SunshineGestureEvent.MoveAbsolute(position.x, position.y))
                    }
                    if (position != null || held.isNotEmpty()) pointer.consume()
                }
            }
        } finally {
            release()
        }
    }
}
