package com.lumina.ui.viewmodel.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Frequent pointer updates belong to the canvas, independently of session navigation and controls. */
class SessionPointerController {
    private var lastMoveMs = 0L

    fun drag(
        deltaX: Float,
        deltaY: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        frame: com.lumina.engine.protocol.VideoFrame,
    ): com.lumina.engine.protocol.InputEvent.MouseMove? {
        val (point, normalized) = SessionInputMath.trackpadDrag(
            cursorX = current.value.x,
            cursorY = current.value.y,
            deltaX = deltaX,
            deltaY = deltaY,
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            frameWidth = frame.width,
            frameHeight = frame.height,
        ) ?: return null
        lastMoveMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
        val before = SessionInputMath.normalizedToFrame(current.value.x, current.value.y, frame.width, frame.height)
        move(normalized.first, normalized.second)
        // Under a whole pixel the cursor still advances; there is just nothing new to send.
        if (point == before) return null
        return com.lumina.engine.protocol.InputEvent.MouseMove(point.x, point.y, frame.width, frame.height)
    }

    /** This device moved the pointer by another route; the computer's echo waits until it's idle. */
    fun moveLocally(x: Float, y: Float) {
        lastMoveMs = kotlin.time.Clock.System.now().toEpochMilliseconds()
        move(x, y)
    }

    fun followRemote(x: Float, y: Float) {
        if (idle()) move(x, y)
    }

    /** This device hasn't moved the pointer lately, so the computer's position is the truth. */
    fun idle(): Boolean = kotlin.time.Clock.System.now().toEpochMilliseconds() - lastMoveMs >= 400

    data class Position(val x: Float = 0.5f, val y: Float = 0.5f)

    private val current = MutableStateFlow(Position())
    val position = current.asStateFlow()

    fun move(x: Float, y: Float) {
        if (x.isFinite() && y.isFinite()) current.value = Position(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    fun reset() {
        lastMoveMs = 0L
        current.value = Position()
    }
}
