package com.lumina.ui.platform

import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import com.lumina.engine.sunshine.SunshineInputEvent

/**
 * Android hardware keyboards, mirroring the desktop actual: Compose Key events map through
 * [sunshineVirtualKeyFor] to Sunshine input; unmodified printable presses commit text.
 * The modifier stays inert while disabled or the window is unfocused, and a changed
 * [targetKey] starts from a clean slate (all keys released).
 */
@Composable
actual fun Modifier.sunshineHardwareInput(enabled: Boolean, targetKey: Any?, onInput: (SunshineInputEvent) -> Unit): Modifier {
    val keys = remember(targetKey) { SunshineHardwareKeyTracker(onInput) }
    val focus = remember { FocusRequester() }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    DisposableEffect(keys, enabled, windowFocused) {
        // A changed target must never inherit keys held for its predecessor.
        keys.releaseAll()
        onDispose { keys.releaseAll() }
    }
    if (!enabled || !windowFocused) return this
    return this.focusRequester(focus)
        .onFocusChanged { if (!it.isFocused) keys.releaseAll() }
        .pointerInput(focus) { detectTapGestures { focus.requestFocus() } }
        .onPreviewKeyEvent { event ->
            val code = sunshineVirtualKeyFor(event.key)
            when (event.type) {
                KeyEventType.KeyDown -> {
                    val text = if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                        sunshineTypedText(event.utf16CodePoint)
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
