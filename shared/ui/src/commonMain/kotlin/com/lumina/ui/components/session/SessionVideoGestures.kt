package com.lumina.ui.components.session

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.platform.LuminaHapticFeedback
import com.lumina.ui.platform.LuminaHapticType
import com.lumina.ui.platform.NoOpLuminaHaptics
import com.lumina.ui.platform.supportsTabletViewportGestures
import com.lumina.ui.res.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Arbitrate every interaction from one pointer-input coroutine. Tap and drag
 * detectors are both suspending gesture loops, so placing them sequentially
 * makes the second detector unreachable. This state machine decides tap,
 * long-press, drag, or cancellation from the same pointer stream and owns all
 * release cleanup.
 */
internal fun Modifier.sessionVideoCanvasGestures(
    frameWidth: Int,
    frameHeight: Int,
    remoteInputEnabled: Boolean,
    collaborationPointerEnabled: Boolean,
    pointerMode: RemotePointerMode,
    haptics: LuminaHapticFeedback = NoOpLuminaHaptics,
    supportsTabletGestures: Boolean = supportsTabletViewportGestures,
    onPointerMove: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onAbsoluteTap: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteMove: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteButtonDown: (Float, Float, Int) -> Unit = { _, _, _ -> },
    onAbsoluteButtonUp: (Int) -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
): Modifier = composed {
    // The pointer coroutine survives ordinary recomposition. Keep the callbacks
    // current without restarting an in-flight gesture; behavior keys below still
    // restart it when the input mode or surface capability actually changes.
    val currentHaptics by rememberUpdatedState(haptics)
    val currentOnPointerMove by rememberUpdatedState(onPointerMove)
    val currentOnAbsoluteTap by rememberUpdatedState(onAbsoluteTap)
    val currentOnAbsoluteMove by rememberUpdatedState(onAbsoluteMove)
    val currentOnAbsoluteButtonDown by rememberUpdatedState(onAbsoluteButtonDown)
    val currentOnAbsoluteButtonUp by rememberUpdatedState(onAbsoluteButtonUp)
    val currentOnTrackpadTap by rememberUpdatedState(onTrackpadTap)
    val currentOnTrackpadDrag by rememberUpdatedState(onTrackpadDrag)
    val currentOnRightClick by rememberUpdatedState(onRightClick)
    val currentOnMouseScroll by rememberUpdatedState(onMouseScroll)

    sessionVideoMouseInput(
        frameWidth,
        frameHeight,
        remoteInputEnabled,
        currentOnAbsoluteMove,
        currentOnAbsoluteButtonDown,
        currentOnAbsoluteButtonUp,
        onPointerMove = { x, y, active -> if (collaborationPointerEnabled) currentOnPointerMove(x, y, active) },
    ).pointerInput(
        frameWidth,
        frameHeight,
        remoteInputEnabled,
        collaborationPointerEnabled,
        pointerMode,
        supportsTabletGestures,
    ) {
        if (!remoteInputEnabled && !collaborationPointerEnabled) return@pointerInput

        val touchMode =
            when {
                remoteInputEnabled && pointerMode == RemotePointerMode.ABSOLUTE -> SessionCanvasGestureMode.ABSOLUTE
                remoteInputEnabled && pointerMode == RemotePointerMode.TRACKPAD -> SessionCanvasGestureMode.TRACKPAD
                collaborationPointerEnabled -> SessionCanvasGestureMode.COLLABORATION
                else -> return@pointerInput
            }
        val mode = touchMode

        var absoluteDragActive = false
        var collaborationPointerActive = false
        // The trackpad feel shared with the docked pad: acceleration and a brief flick glide.
        val motion = TrackpadMotion(density)
        var glide: Job? = null

        /** Accelerated desktop pixels, handed on as picture pixels (the session maps them back). */
        fun trackpadMove(finger: Offset, uptimeMillis: Long) {
            val desktop = motion.pointer(finger, uptimeMillis)
            val fit = minOf(size.width.toFloat() / frameWidth.coerceAtLeast(1), size.height.toFloat() / frameHeight.coerceAtLeast(1))
            currentOnTrackpadDrag(desktop.x * fit, desktop.y * fit, size.width.toFloat(), size.height.toFloat())
        }

        fun map(position: Offset): Pair<Float, Float> =
            mapToFrame(position.x, position.y, Size(size.width.toFloat(), size.height.toFloat()), frameWidth, frameHeight)

        fun releaseActiveInput() {
            if (absoluteDragActive) {
                absoluteDragActive = false
                currentOnAbsoluteButtonUp(0)
            }
            if (collaborationPointerActive) {
                collaborationPointerActive = false
                currentOnPointerMove(0f, 0f, false)
            }
        }

        fun startDrag(position: Offset) {
            val (x, y) = map(position)
            when (mode) {
                SessionCanvasGestureMode.ABSOLUTE -> {
                    absoluteDragActive = true
                    if (collaborationPointerEnabled) {
                        collaborationPointerActive = true
                        currentOnPointerMove(x, y, true)
                    }
                    currentOnAbsoluteButtonDown(x, y, 0)
                }
                SessionCanvasGestureMode.TRACKPAD -> {
                    if (supportsTabletGestures) currentHaptics.perform(LuminaHapticType.EdgePan)
                    if (collaborationPointerEnabled) {
                        collaborationPointerActive = true
                        currentOnPointerMove(x, y, true)
                    }
                }
                SessionCanvasGestureMode.COLLABORATION -> {
                    collaborationPointerActive = true
                    currentOnPointerMove(x, y, true)
                }
            }
        }

        fun updateDrag(position: Offset, delta: Offset, uptimeMillis: Long) {
            val (x, y) = map(position)
            when (mode) {
                SessionCanvasGestureMode.ABSOLUTE -> {
                    if (collaborationPointerEnabled) currentOnPointerMove(x, y, true)
                    currentOnAbsoluteMove(x, y)
                }
                SessionCanvasGestureMode.TRACKPAD -> {
                    if (supportsTabletGestures) {
                        val (scrollX, scrollY) = computeTrackpadScroll(delta.x, delta.y)
                        if (scrollX != 0 || scrollY != 0) currentOnMouseScroll(scrollX, scrollY)
                    } else {
                        trackpadMove(delta, uptimeMillis)
                    }
                    if (collaborationPointerEnabled) currentOnPointerMove(x, y, true)
                }
                SessionCanvasGestureMode.COLLABORATION -> currentOnPointerMove(x, y, true)
            }
        }

        fun emitLongPress(position: Offset) {
            val (x, y) = map(position)
            currentHaptics.perform(LuminaHapticType.LongPress)
            currentOnRightClick(x, y)
        }

        coroutineScope {
            val glideScope = this
            try {
                awaitEachGesture {
                    // This handler deliberately arbitrates against the viewport
                    // detector and should observe a contact even if another pointer
                    // modifier consumed its down event before this pass.
                    val down = awaitFirstDown(
                        requireUnconsumed = false,
                        pass = PointerEventPass.Initial,
                    )
                    // The physical mouse modifier owns its buttons and motion.
                    // A new touch catches a gliding pointer at once.
                    glide?.cancel()
                    glide = null
                    if (remoteInputEnabled && down.type == PointerType.Mouse) return@awaitEachGesture
                    down.consume()
                    motion.reset(down.uptimeMillis)
                    val velocity = VelocityTracker()
                    velocity.addPosition(down.uptimeMillis, down.position)

                    var lastPosition = down.position
                    var state = SessionCanvasGestureState.Pressed
                    var lastUptimeMillis = down.uptimeMillis

                    try {
                        while (true) {
                            val elapsedMillis = lastUptimeMillis - down.uptimeMillis
                            val remainingLongPressMillis =
                                viewConfiguration.longPressTimeoutMillis - elapsedMillis
                            val event =
                                if (state == SessionCanvasGestureState.Pressed && remainingLongPressMillis > 0L) {
                                    withTimeoutOrNull(remainingLongPressMillis) {
                                        awaitPointerEvent(PointerEventPass.Initial)
                                    }
                                } else {
                                    awaitPointerEvent(PointerEventPass.Initial)
                                }

                            if (event == null) {
                                if (state == SessionCanvasGestureState.Pressed) {
                                    state = SessionCanvasGestureState.LongPressed
                                    if (mode != SessionCanvasGestureMode.COLLABORATION) {
                                        emitLongPress(down.position)
                                    }
                                }
                                continue
                            }

                            lastUptimeMillis = event.changes.maxOfOrNull { it.uptimeMillis } ?: lastUptimeMillis
                            if (event.changes.any { it.isConsumed }) {
                                state = SessionCanvasGestureState.Cancelled
                                break
                            }
                            if (event.changes.count { it.pressed } > 1) {
                                // Pinch/viewport gestures own multi-pointer input. Do not
                                // turn their release into a click or a stuck drag.
                                state = SessionCanvasGestureState.Cancelled
                                break
                            }
                            if (event.changes.any { it.id != down.id }) {
                                state = SessionCanvasGestureState.Cancelled
                                break
                            }

                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                state = SessionCanvasGestureState.Cancelled
                                break
                            }

                            val elapsedAtEvent = change.uptimeMillis - down.uptimeMillis
                            val distanceFromDown = (change.position - down.position).getDistance()
                            var startedDragging = false
                            if (state == SessionCanvasGestureState.Pressed) {
                                when {
                                    distanceFromDown > viewConfiguration.touchSlop && change.pressed -> {
                                        state = SessionCanvasGestureState.Dragging
                                        startedDragging = true
                                        startDrag(change.position)
                                    }
                                    elapsedAtEvent >= viewConfiguration.longPressTimeoutMillis -> {
                                        if (mode != SessionCanvasGestureMode.COLLABORATION) {
                                            state = SessionCanvasGestureState.LongPressed
                                            emitLongPress(down.position)
                                        }
                                    }
                                }
                            }

                            if (!change.pressed) {
                                if (state == SessionCanvasGestureState.Dragging && change.position != lastPosition) {
                                    updateDrag(change.position, change.position - lastPosition, change.uptimeMillis)
                                }
                                event.changes.forEach { it.consume() }
                                break
                            }

                            if (state == SessionCanvasGestureState.Dragging && !startedDragging) {
                                updateDrag(change.position, change.position - lastPosition, change.uptimeMillis)
                            }
                            velocity.addPosition(change.uptimeMillis, change.position)
                            lastPosition = change.position
                            event.changes.forEach { it.consume() }
                        }

                        if (state == SessionCanvasGestureState.Dragging &&
                            mode == SessionCanvasGestureMode.TRACKPAD &&
                            !supportsTabletGestures
                        ) {
                            val measured = velocity.calculateVelocity()
                            glide = glideScope.launch {
                                TrackpadMotion.glide(Offset(measured.x, measured.y), lastUptimeMillis) { step, at ->
                                    trackpadMove(step, at)
                                }
                            }
                        }
                        if (state == SessionCanvasGestureState.Pressed) {
                            when (mode) {
                                SessionCanvasGestureMode.ABSOLUTE -> {
                                    val (x, y) = map(lastPosition)
                                    currentHaptics.perform(LuminaHapticType.Tap)
                                    currentOnAbsoluteTap(x, y)
                                }
                                SessionCanvasGestureMode.TRACKPAD -> {
                                    currentHaptics.perform(LuminaHapticType.Tap)
                                    currentOnTrackpadTap()
                                }
                                SessionCanvasGestureMode.COLLABORATION -> Unit
                            }
                        }
                    } finally {
                        releaseActiveInput()
                    }
                }
            } finally {
                releaseActiveInput()
            }
        }
    }
}

private enum class SessionCanvasGestureMode {
    ABSOLUTE,
    TRACKPAD,
    COLLABORATION,
}

private enum class SessionCanvasGestureState {
    Pressed,
    Dragging,
    LongPressed,
    Cancelled,
}
