package com.lumina.ui.viewmodel.session

import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsInput
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.RemoteSpecialKey
import com.lumina.ui.components.RemoteTextDeliveryMode
import com.lumina.ui.components.resolvedKeyCode
import org.koin.core.annotation.Factory

/** Keep semantic text input bounded to the host input injector's wire limit. */
internal const val MAX_SESSION_TEXT_BYTES = 16 * 1024

/**
 * Validate the semantic text payload before it reaches a platform transport.
 * This mirrors the host's non-empty, NUL-free, 16 KiB UTF-8 boundary while
 * rejecting unpaired UTF-16 surrogates that cannot be serialized faithfully.
 */
internal fun isValidSessionText(text: String): Boolean {
    if (text.isEmpty()) return false

    var utf8Bytes = 0
    var index = 0
    while (index < text.length) {
        val codeUnit = text[index].code
        when {
            codeUnit == 0 -> return false
            codeUnit in 0xD800..0xDBFF -> {
                if (index + 1 >= text.length) return false
                val low = text[index + 1].code
                if (low !in 0xDC00..0xDFFF) return false
                utf8Bytes += 4
                index += 2
            }
            codeUnit in 0xDC00..0xDFFF -> return false
            codeUnit <= 0x7F -> {
                utf8Bytes += 1
                index++
            }
            codeUnit <= 0x7FF -> {
                utf8Bytes += 2
                index++
            }
            else -> {
                utf8Bytes += 3
                index++
            }
        }
        if (utf8Bytes > MAX_SESSION_TEXT_BYTES) return false
    }
    return utf8Bytes > 0
}

/**
 * Reference frame the video-free input route reports pointer positions in: the
 * host's default stream configuration, whose input mapping rescales positions
 * to the real display.
 */
internal const val SESSION_INPUT_REFERENCE_WIDTH = 1920
internal const val SESSION_INPUT_REFERENCE_HEIGHT = 1080

/**
 * Maps the remote's Sunshine-shaped literal input onto the engine's wire input
 * events for the video-free route (MSG_INPUT on the session connection). Button
 * indices and key codes already match both wires (0 left, 1 right, 2 middle;
 * Windows virtual-key codes). The host injects absolute positions only, so
 * relative motion is applied to a tracked cursor position.
 */
internal class SessionLiteralInputMapper(
    private val referenceWidth: Int = SESSION_INPUT_REFERENCE_WIDTH,
    private val referenceHeight: Int = SESSION_INPUT_REFERENCE_HEIGHT,
) {
    private var cursorX = referenceWidth / 2
    private var cursorY = referenceHeight / 2

    fun apply(event: SunshineInputEvent): InputEvent? = when (event) {
        is SunshineInputEvent.MoveAbsolute -> {
            cursorX = (event.x * referenceWidth).toInt().coerceIn(0, referenceWidth - 1)
            cursorY = (event.y * referenceHeight).toInt().coerceIn(0, referenceHeight - 1)
            InputEvent.MouseMove(cursorX, cursorY)
        }
        is SunshineInputEvent.MoveRelative -> {
            cursorX = (cursorX + event.dx).toInt().coerceIn(0, referenceWidth - 1)
            cursorY = (cursorY + event.dy).toInt().coerceIn(0, referenceHeight - 1)
            InputEvent.MouseMove(cursorX, cursorY)
        }
        is SunshineInputEvent.Button -> InputEvent.MouseButton(event.button, event.pressed)
        is SunshineInputEvent.Scroll -> InputEvent.MouseScroll(event.dx.toInt(), event.dy.toInt())
        is SunshineInputEvent.Key -> InputEvent.Key(event.keyCode, event.pressed)
        is SunshineInputEvent.Text -> InputEvent.Text(event.text)
    }

    fun applyAll(events: List<SunshineInputEvent>): List<InputEvent> = events.mapNotNull(::apply)
}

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
        if (!isValidSessionText(text) || !permissions.allowsInput()) return null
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
        if (!permissions.allowsInput() || !event.isValidTextInput()) return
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
        if (!isValidSessionText(text) || !permissions.allowsInput()) return null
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

private fun InputEvent.isValidTextInput(): Boolean = when (this) {
    is InputEvent.Text -> isValidSessionText(text)
    is InputEvent.PasteText -> isValidSessionText(text)
    else -> true
}
