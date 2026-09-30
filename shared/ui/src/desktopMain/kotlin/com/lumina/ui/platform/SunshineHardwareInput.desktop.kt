package com.lumina.ui.platform

import androidx.compose.foundation.focusable
import androidx.compose.runtime.*
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalWindowInfo
import com.lumina.engine.sunshine.SunshineInputEvent
import java.awt.event.KeyEvent as AwtKeyEvent

/** Keeps physical key ownership separate from text commits and local UI focus. */
internal class SunshineHardwareKeys(private val send: (SunshineInputEvent) -> Unit) {
    private val held = linkedSetOf<Int>()
    private val textKeys = mutableSetOf<Int>()

    fun press(code: Int, text: String?) {
        // A mapped physical ASCII key must stay a key event. Sunshine's Linux
        // Unicode path uses Ctrl+Shift+U, which terminals such as Alacritty do
        // not implement. Keep text commits for Unicode and unmapped IME keys.
        val textCommit = text != null && (code == 0 || text.length != 1 || text[0] !in ' '..'~')
        if (textCommit) {
            if (held.remove(code)) send(SunshineInputEvent.Key(code, false))
            textKeys.add(code)
            send(SunshineInputEvent.Text(requireNotNull(text)))
        } else if (code != 0) {
            textKeys.remove(code)
            held.add(code)
            send(SunshineInputEvent.Key(code, true))
        }
    }

    fun release(code: Int) {
        if (textKeys.remove(code)) return
        if (held.remove(code)) send(SunshineInputEvent.Key(code, false))
    }

    fun releaseAll() {
        held.toList().asReversed().forEach { send(SunshineInputEvent.Key(it, false)) }
        held.clear()
        textKeys.clear()
    }
}

internal fun sunshineVirtualKey(native: Int): Int = when (native) {
    AwtKeyEvent.VK_SHIFT -> 0xA0
    AwtKeyEvent.VK_CONTROL -> 0xA2
    AwtKeyEvent.VK_ALT, AwtKeyEvent.VK_ALT_GRAPH -> 0xA4
    AwtKeyEvent.VK_META, AwtKeyEvent.VK_WINDOWS -> 0x5B
    AwtKeyEvent.VK_ENTER -> 0x0D
    AwtKeyEvent.VK_DELETE -> 0x2E
    AwtKeyEvent.VK_INSERT -> 0x2D
    AwtKeyEvent.VK_COMMA -> 0xBC
    AwtKeyEvent.VK_PERIOD -> 0xBE
    AwtKeyEvent.VK_MINUS -> 0xBD
    AwtKeyEvent.VK_EQUALS -> 0xBB
    AwtKeyEvent.VK_SEMICOLON -> 0xBA
    AwtKeyEvent.VK_SLASH -> 0xBF
    AwtKeyEvent.VK_BACK_QUOTE -> 0xC0
    AwtKeyEvent.VK_OPEN_BRACKET -> 0xDB
    AwtKeyEvent.VK_BACK_SLASH -> 0xDC
    AwtKeyEvent.VK_CLOSE_BRACKET -> 0xDD
    AwtKeyEvent.VK_QUOTE -> 0xDE
    else -> native.takeIf { it in 1..255 } ?: 0
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
actual fun Modifier.sunshineHardwareInput(enabled: Boolean, targetKey: Any?, onInput: (SunshineInputEvent) -> Unit): Modifier {
    val keys = remember(targetKey) { SunshineHardwareKeys(onInput) }
    val focus = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    DisposableEffect(keys, enabled, windowFocused) {
        // A changed target must never inherit keys held for its predecessor.
        keys.releaseAll()
        onDispose { keys.releaseAll() }
    }
    // Keep the surface focusable while the window observer catches up.
    // Preview keys only arrive after this surface receives component focus.
    if (!enabled) return this
    return this.focusRequester(focus)
        .onFocusChanged { if (!it.isFocused) keys.releaseAll() }
        .onPointerEvent(PointerEventType.Press) { focus.requestFocus() }
        .onPreviewKeyEvent { event ->
            val code = sunshineVirtualKey(event.key.nativeKeyCode)
            when (event.type) {
                KeyEventType.KeyDown -> {
                    val text = if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                        typedCodePointText(event.utf16CodePoint)
                    } else {
                        null
                    }
                    keys.press(code, text)
                    code != 0 || text != null
                }
                KeyEventType.KeyUp -> {
                    keys.release(code)
                    code != 0
                }
                else -> false
            }
        }.focusable()
}
