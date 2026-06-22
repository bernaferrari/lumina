package com.luminaflex.ui.viewmodel.session

import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.ui.components.RemoteSpecialKey
import com.luminaflex.ui.components.RemoteTextDeliveryMode
import com.luminaflex.ui.components.resolvedKeyCode
import org.koin.core.annotation.Factory

/**
 * Session input dispatch helpers (engine sends only; VM owns permission checks + Orbit).
 */
@Factory
class SessionInputActions {
    suspend fun sendKeyTap(engine: ProtocolEngine?, keyCode: Int) {
        if (keyCode == 0) return
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = true))
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = false))
    }

    suspend fun sendSpecialKey(engine: ProtocolEngine?, key: RemoteSpecialKey, isVncSession: Boolean) {
        sendKeyTap(engine, key.resolvedKeyCode(isVncSession))
    }

    suspend fun sendKeyCode(engine: ProtocolEngine?, keyCode: Int, isVncSession: Boolean) {
        val code = RemoteSpecialKey(label = "", keyCode = keyCode).resolvedKeyCode(isVncSession)
        sendKeyTap(engine, code)
    }

    suspend fun sendEvent(engine: ProtocolEngine?, event: InputEvent) {
        engine?.sendInputEvent(event)
    }

    suspend fun sendAbsoluteTap(engine: ProtocolEngine?, frame: VideoFrame, normalizedX: Float, normalizedY: Float) {
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    suspend fun sendTrackpadTap(engine: ProtocolEngine?, frame: VideoFrame, cursorX: Float, cursorY: Float) {
        sendAbsoluteTap(engine, frame, cursorX, cursorY)
    }

    suspend fun sendAbsoluteMove(engine: ProtocolEngine?, frame: VideoFrame, normalizedX: Float, normalizedY: Float) {
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y))
    }

    suspend fun sendAbsoluteDragStart(engine: ProtocolEngine?, frame: VideoFrame, normalizedX: Float, normalizedY: Float) {
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
    }

    suspend fun sendAbsoluteDragEnd(engine: ProtocolEngine?) {
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    suspend fun sendRightClick(engine: ProtocolEngine?, frame: VideoFrame, normalizedX: Float, normalizedY: Float) {
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 1, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 1, pressed = false))
    }

    suspend fun sendScroll(engine: ProtocolEngine?, deltaX: Int, deltaY: Int) {
        if (deltaX == 0 && deltaY == 0) return
        engine?.sendInputEvent(InputEvent.MouseScroll(deltaX, deltaY))
    }

    suspend fun sendText(
        engine: ProtocolEngine?,
        text: String,
        mode: RemoteTextDeliveryMode,
    ): Result<Unit>? {
        if (text.isEmpty()) return null
        return when (mode) {
            RemoteTextDeliveryMode.PASTE -> engine?.sendPasteText(text)
            RemoteTextDeliveryMode.TYPE -> engine?.sendTextInput(text)
        }
    }

    fun trackpadDragResult(
        cursorX: Float,
        cursorY: Float,
        deltaX: Float,
        deltaY: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        frame: VideoFrame,
    ) = SessionInputMath.trackpadDrag(
        cursorX = cursorX,
        cursorY = cursorY,
        deltaX = deltaX,
        deltaY = deltaY,
        canvasWidth = canvasWidth,
        canvasHeight = canvasHeight,
        frameWidth = frame.width,
        frameHeight = frame.height,
    )
}
