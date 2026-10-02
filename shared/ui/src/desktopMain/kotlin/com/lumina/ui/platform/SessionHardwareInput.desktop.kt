package com.lumina.ui.platform

import androidx.compose.foundation.focusable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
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
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.session.SessionInputMath
import com.lumina.ui.viewmodel.session.SessionModifierTracker
import kotlinx.coroutines.delay
import java.awt.event.KeyEvent as AwtKeyEvent

@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun Modifier.sessionHardwareInput(enabled: Boolean, reverseScroll: Boolean, viewModel: SessionViewModel): Modifier {
    LaunchedEffect(enabled) {
        if (!enabled) {
            viewModel.flushRemoteModifiers()
            return@LaunchedEffect
        }
        while (true) {
            viewModel.pollRemoteKeyRepeat()
            delay(16)
        }
    }
    DisposableEffect(enabled) {
        onDispose { viewModel.flushRemoteModifiers() }
    }
    val imeCommittedKeys = remember { mutableSetOf<Int>() }
    val windowHost = rememberSessionWindowHost()
    if (!enabled) return this
    return this
        .sessionFocusedHardwareInput(onFocusLost = {
            imeCommittedKeys.clear()
            viewModel.flushRemoteModifiers()
        }) { event ->
            // Local shortcuts, as in VMware and Remote Desktop, never reach the remote computer.
            if (event.isCtrlPressed && event.isAltPressed && !event.isShiftPressed) {
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        if (event.type == KeyEventType.KeyDown && windowHost.supportsFullscreen) windowHost.toggleFullscreen()
                        return@sessionFocusedHardwareInput windowHost.supportsFullscreen
                    }
                    // Ctrl+Alt+End stands in for Ctrl+Alt+Delete, which the local OS keeps for itself.
                    Key.MoveEnd -> {
                        when (event.type) {
                            KeyEventType.KeyDown -> viewModel.sendRemoteKeyDown(AwtKeyEvent.VK_DELETE)
                            KeyEventType.KeyUp -> viewModel.sendRemoteKeyUp(AwtKeyEvent.VK_DELETE)
                        }
                        return@sessionFocusedHardwareInput true
                    }
                }
            }
            val keyCode = composeKeyCode(event.key.nativeKeyCode)
            when (event.type) {
                KeyEventType.KeyDown -> {
                    if (SessionModifierTracker.isModifierKey(keyCode)) {
                        imeCommittedKeys.remove(keyCode)
                        viewModel.sendRemoteKeyDown(keyCode)
                        return@sessionFocusedHardwareInput true
                    }
                    val typed = event.utf16CodePoint
                    val typedText = typedCodePointText(typed)
                    if (typedText != null &&
                        !event.isCtrlPressed &&
                        !event.isMetaPressed &&
                        !event.isAltPressed
                    ) {
                        imeCommittedKeys.add(keyCode)
                        viewModel.sendImeCommit(typedText)
                        return@sessionFocusedHardwareInput true
                    }
                    imeCommittedKeys.remove(keyCode)
                    viewModel.sendRemoteKeyDown(keyCode)
                    true
                }
                KeyEventType.KeyUp -> {
                    if (imeCommittedKeys.remove(keyCode)) {
                        return@sessionFocusedHardwareInput true
                    }
                    viewModel.sendRemoteKeyUp(keyCode)
                    true
                }
                else -> false
            }
        }.onPointerEvent(PointerEventType.Scroll) { pointerEvent ->
            val change = pointerEvent.changes.firstOrNull() ?: return@onPointerEvent
            val (dx, dy) =
                SessionInputMath.mapScrollDelta(
                    pixelDeltaX = change.scrollDelta.x,
                    pixelDeltaY = change.scrollDelta.y,
                    naturalScroll = reverseScroll,
                    pixelsPerUnit = 1f,
                )
            if (dx != 0 || dy != 0) {
                viewModel.sendMouseScroll(dx, dy)
                change.consume()
            }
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

private fun composeKeyCode(nativeCode: Int): Int = when (nativeCode) {
    AwtKeyEvent.VK_SHIFT -> 16
    AwtKeyEvent.VK_CONTROL -> 17
    AwtKeyEvent.VK_ALT -> 18
    AwtKeyEvent.VK_META, AwtKeyEvent.VK_WINDOWS -> 91
    else -> nativeCode
}

/** Key handlers must wrap the focus target to receive its events. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun Modifier.sessionFocusedHardwareInput(onFocusLost: () -> Unit, onKey: (KeyEvent) -> Boolean): Modifier {
    val focus = remember { FocusRequester() }
    return this.focusRequester(focus)
        .onFocusChanged { if (!it.isFocused) onFocusLost() }
        .onPointerEvent(PointerEventType.Press) { focus.requestFocus() }
        .onPreviewKeyEvent(onKey)
        .focusable()
}
