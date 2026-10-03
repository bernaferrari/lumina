package com.lumina.ui.platform

import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalWindowInfo
import com.lumina.ui.viewmodel.SessionViewModel
import kotlinx.coroutines.delay
import java.awt.event.KeyEvent as AwtKeyEvent

@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun Modifier.sessionHardwareInput(enabled: Boolean, reverseScroll: Boolean, viewModel: SessionViewModel): Modifier {
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val keys = remember(viewModel) {
        SessionDesktopKeys(
            sendKey = { code, pressed -> if (pressed) viewModel.sendRemoteKeyDown(code) else viewModel.sendRemoteKeyUp(code) },
            sendText = { viewModel.sendImeCommit(it) },
        )
    }
    LaunchedEffect(enabled, windowFocused) {
        if (!enabled || !windowFocused) {
            keys.releaseAll()
            viewModel.flushRemoteModifiers()
            return@LaunchedEffect
        }
        while (true) {
            viewModel.pollRemoteKeyRepeat()
            delay(16)
        }
    }
    DisposableEffect(enabled) {
        onDispose {
            keys.releaseAll()
            viewModel.flushRemoteModifiers()
        }
    }
    val windowHost = rememberSessionWindowHost()
    if (!enabled) return this
    return this
        .sessionFocusedHardwareInput(onFocusLost = {
            keys.releaseAll()
            viewModel.flushRemoteModifiers()
        }) { event ->
            // Local shortcuts, as in VMware and Remote Desktop, never reach the remote computer.
            if (event.isCtrlPressed && event.isAltPressed && !event.isShiftPressed) {
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        if (event.type == KeyEventType.KeyDown && windowHost.supportsFullscreen) {
                            keys.releaseAll()
                            windowHost.toggleFullscreen()
                        }
                        return@sessionFocusedHardwareInput windowHost.supportsFullscreen
                    }
                    // Ctrl+Alt+End stands in for Ctrl+Alt+Delete, which the local OS keeps for itself.
                    Key.MoveEnd -> {
                        when (event.type) {
                            KeyEventType.KeyDown -> keys.press(0x2E, null)
                            KeyEventType.KeyUp -> keys.release(0x2E)
                        }
                        return@sessionFocusedHardwareInput true
                    }
                }
            }
            val keyCode = composeKeyCode(event.key.nativeKeyCode)
            when (event.type) {
                KeyEventType.KeyDown -> {
                    val text = if (!event.isCtrlPressed &&
                        !event.isMetaPressed &&
                        !event.isAltPressed
                    ) {
                        typedCodePointText(event.utf16CodePoint)
                    } else {
                        null
                    }
                    keys.press(keyCode, text)
                    keyCode != 0 || text != null
                }
                KeyEventType.KeyUp -> {
                    // Drain Ctrl+Alt+End even if its modifiers were released first.
                    if (event.key == Key.MoveEnd && keys.isHeld(0x2E)) keys.release(0x2E) else keys.release(keyCode)
                    keyCode != 0
                }
                else -> false
            }
        }.sessionDesktopScrollInput(windowFocused, reverseScroll) { dx, dy -> viewModel.sendMouseScroll(dx, dy) }
}

/** Own physical keys until release or focus loss; Unicode commits never invent key-up packets. */
internal class SessionDesktopKeys(private val sendKey: (Int, Boolean) -> Unit, private val sendText: (String) -> Unit) {
    private val held = linkedSetOf<Int>()
    private val textKeys = mutableSetOf<Int>()

    fun isHeld(code: Int): Boolean = code in held

    fun press(code: Int, text: String?) {
        val commit = text != null && (code == 0 || text.length != 1 || text[0] !in ' '..'~')
        if (commit) {
            if (held.remove(code)) sendKey(code, false)
            textKeys.add(code)
            sendText(requireNotNull(text))
        } else if (code != 0) {
            textKeys.remove(code)
            if (held.add(code)) sendKey(code, true)
        }
    }

    fun release(code: Int) {
        if (textKeys.remove(code)) return
        if (held.remove(code)) sendKey(code, false)
    }

    fun releaseAll() {
        val released = held.toList().asReversed()
        held.clear()
        textKeys.clear()
        released.forEach { sendKey(it, false) }
    }
}

/** Retain smooth trackpad deltas until the ordered input mapper can accumulate whole wheel ticks. */
@OptIn(ExperimentalComposeUiApi::class)
internal fun Modifier.sessionDesktopScrollInput(
    windowFocused: Boolean,
    reverseScroll: Boolean,
    onScroll: (Float, Float) -> Unit,
): Modifier = onPointerEvent(PointerEventType.Scroll) { event ->
    val change = event.changes.firstOrNull() ?: return@onPointerEvent
    if (!windowFocused || change.isConsumed) return@onPointerEvent
    val dx = change.scrollDelta.x
    val dy = if (reverseScroll) -change.scrollDelta.y else change.scrollDelta.y
    if (dx.isFinite() && dy.isFinite() && (dx != 0f || dy != 0f)) {
        onScroll(dx, dy)
        change.consume()
    }
}

/**
 * Compose reports the Unicode scalar value, not necessarily a UTF-16 code
 * unit. Keeping this conversion at the desktop IME boundary preserves emoji
 * and supplementary-plane scripts while still filtering control characters.
 */
internal fun typedCodePointText(codePoint: Int): String? {
    if (!Character.isValidCodePoint(codePoint) ||
        Character.isISOControl(codePoint) ||
        codePoint == AwtKeyEvent.CHAR_UNDEFINED.code ||
        codePoint in 0xD800..0xDFFF
    ) {
        return null
    }
    return String(Character.toChars(codePoint))
}

internal fun composeKeyCode(nativeCode: Int): Int = desktopVirtualKey(nativeCode)

/** Key handlers must wrap the focus target to receive its events. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.sessionFocusedHardwareInput(onFocusLost: () -> Unit, onKey: (KeyEvent) -> Boolean): Modifier {
    val focus = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val release by rememberUpdatedState(onFocusLost)
    LaunchedEffect(windowFocused) { if (!windowFocused) release() }
    DisposableEffect(Unit) { onDispose { release() } }
    return this.focusRequester(focus)
        .onFocusChanged { if (!it.isFocused) onFocusLost() }
        .onPointerEvent(PointerEventType.Press) { focus.requestFocus() }
        .onPreviewKeyEvent { event -> windowFocused && onKey(event) }
        .focusable()
}
