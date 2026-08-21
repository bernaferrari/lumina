package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.security.SessionPermissions
import com.luminaflex.domain.security.allowsInput
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.ui.components.RemoteSpecialKey
import com.luminaflex.ui.components.RemoteTextDeliveryMode
import com.luminaflex.ui.components.resolvedKeyCode
import org.koin.core.annotation.Factory

/**
 * Session input dispatch helpers (engine sends only; VM owns Orbit). Each helper
 * consults the viewer-side [SessionPermissions] profile via [allowsInput] before
 * dispatching, so a watch-only / input-restricted viewer never emits input.
 */
@Factory
class SessionInputActions {
    val keyRepeat = SessionKeyRepeat()
    val modifiers = SessionModifierTracker()
    private val clockOrigin = kotlin.time.TimeSource.Monotonic.markNow()

    fun nowMs(): Long = clockOrigin.elapsedNow().inWholeMilliseconds

    suspend fun sendKeyTap(engine: ProtocolEngine?, keyCode: Int, permissions: SessionPermissions) {
        if (keyCode == 0 || !permissions.allowsInput()) return
        val mods = modifiers.modifiers
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = true, modifiers = mods))
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = false, modifiers = mods))
    }

    suspend fun sendKeyDown(engine: ProtocolEngine?, keyCode: Int, nowMs: Long, permissions: SessionPermissions) {
        if (keyCode == 0 || !permissions.allowsInput()) return
        modifiers.onKey(keyCode, pressed = true)
        if (!keyRepeat.onPress(keyCode, modifiers.modifiers, nowMs)) return
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = true, modifiers = modifiers.modifiers))
    }

    suspend fun sendKeyUp(engine: ProtocolEngine?, keyCode: Int, permissions: SessionPermissions) {
        if (keyCode == 0 || !permissions.allowsInput()) return
        keyRepeat.onRelease(keyCode)
        modifiers.onKey(keyCode, pressed = false)
        engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = false, modifiers = modifiers.modifiers))
    }

    suspend fun pollKeyRepeat(engine: ProtocolEngine?, nowMs: Long, permissions: SessionPermissions) {
        if (!permissions.allowsInput()) return
        keyRepeat.poll(nowMs).forEach { held ->
            engine?.sendInputEvent(
                InputEvent.Key(keyCode = held.keyCode, pressed = true, modifiers = held.modifiers),
            )
        }
    }

    suspend fun flushModifiers(engine: ProtocolEngine?, permissions: SessionPermissions) {
        val releasedModifiers = modifiers.reset()
        val releasedKeys = keyRepeat.reset()
        if (!permissions.allowsInput()) return
        val alreadyReleased = releasedModifiers.toHashSet()
        releasedModifiers.forEach { keyCode ->
            engine?.sendInputEvent(InputEvent.Key(keyCode = keyCode, pressed = false, modifiers = 0))
        }
        releasedKeys.forEach { held ->
            if (held.keyCode !in alreadyReleased) {
                engine?.sendInputEvent(
                    InputEvent.Key(keyCode = held.keyCode, pressed = false, modifiers = 0),
                )
            }
        }
    }

    suspend fun sendImeCommit(engine: ProtocolEngine?, text: String, permissions: SessionPermissions): Result<Unit>? {
        if (text.isEmpty() || !permissions.allowsInput()) return null
        return engine?.sendTextInput(text)
    }

    suspend fun sendSpecialKey(engine: ProtocolEngine?, key: RemoteSpecialKey, isVncSession: Boolean, permissions: SessionPermissions) {
        sendKeyTap(engine, key.resolvedKeyCode(isVncSession), permissions)
    }

    suspend fun sendKeyCode(engine: ProtocolEngine?, keyCode: Int, isVncSession: Boolean, permissions: SessionPermissions) {
        val code = RemoteSpecialKey(label = "", keyCode = keyCode).resolvedKeyCode(isVncSession)
        sendKeyTap(engine, code, permissions)
    }

    suspend fun sendEvent(engine: ProtocolEngine?, event: InputEvent, permissions: SessionPermissions) {
        if (!permissions.allowsInput()) return
        engine?.sendInputEvent(event)
    }

    suspend fun sendAbsoluteTap(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        normalizedX: Float,
        normalizedY: Float,
        permissions: SessionPermissions,
    ) {
        if (!permissions.allowsInput()) return
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    suspend fun sendTrackpadTap(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        cursorX: Float,
        cursorY: Float,
        permissions: SessionPermissions,
    ) {
        sendAbsoluteTap(engine, frame, cursorX, cursorY, permissions)
    }

    suspend fun sendAbsoluteMove(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        normalizedX: Float,
        normalizedY: Float,
        permissions: SessionPermissions,
    ) {
        if (!permissions.allowsInput()) return
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y))
    }

    suspend fun sendAbsoluteDragStart(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        normalizedX: Float,
        normalizedY: Float,
        permissions: SessionPermissions,
    ) {
        if (!permissions.allowsInput()) return
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = true))
    }

    suspend fun sendAbsoluteDragEnd(engine: ProtocolEngine?, permissions: SessionPermissions) {
        if (!permissions.allowsInput()) return
        engine?.sendInputEvent(InputEvent.MouseButton(button = 0, pressed = false))
    }

    suspend fun sendRightClick(
        engine: ProtocolEngine?,
        frame: VideoFrame,
        normalizedX: Float,
        normalizedY: Float,
        permissions: SessionPermissions,
    ) {
        if (!permissions.allowsInput()) return
        val point = SessionInputMath.normalizedToFrame(normalizedX, normalizedY, frame.width, frame.height) ?: return
        engine?.sendInputEvent(InputEvent.MouseMove(point.x, point.y))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 1, pressed = true))
        engine?.sendInputEvent(InputEvent.MouseButton(button = 1, pressed = false))
    }

    suspend fun sendScroll(engine: ProtocolEngine?, deltaX: Int, deltaY: Int, permissions: SessionPermissions) {
        if (!permissions.allowsInput()) return
        if (deltaX == 0 && deltaY == 0) return
        engine?.sendInputEvent(InputEvent.MouseScroll(deltaX, deltaY))
    }

    suspend fun sendText(
        engine: ProtocolEngine?,
        text: String,
        mode: RemoteTextDeliveryMode,
        permissions: SessionPermissions,
    ): Result<Unit>? {
        if (text.isEmpty() || !permissions.allowsInput()) return null
        return when (mode) {
            RemoteTextDeliveryMode.PASTE -> engine?.sendPasteText(text)
            RemoteTextDeliveryMode.TYPE -> sendImeCommit(engine, text, permissions)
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
