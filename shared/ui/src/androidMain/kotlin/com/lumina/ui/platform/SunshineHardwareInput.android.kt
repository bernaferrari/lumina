package com.lumina.ui.platform

import androidx.compose.foundation.focusable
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
import androidx.compose.ui.input.pointer.PointerEventType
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
        // Focus release on the enabled→false flip: this gate callback is where the
        // surface drops input, but the Android compose-ui resolved here has no
        // FocusRequester.releaseFocus() (the desktop actual's version does), so the
        // focus itself is left to Compose's own disposal of the gated modifier
        // chain below — the focusRequester modifier leaves composition when the
        // gate turns the chain off, which clears the surface's focus.
        keys.releaseAll()
        onDispose { keys.releaseAll() }
    }
    if (!enabled || !windowFocused) return this
    return this.focusRequester(focus)
        .onFocusChanged { if (!it.isFocused) keys.releaseAll() }
        // Observing, never consuming (N07): the Sunshine gesture handler owns the
        // taps on this node. detectTapGestures competed with it as a consuming
        // recognizer on the same node; this pass only watches for a press to grab
        // keyboard focus and must never consume — no change is marked consumed
        // here, so the gesture handler still sees the full stream in its pass.
        .pointerInput(focus) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type == PointerEventType.Press) focus.requestFocus()
                }
            }
        }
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
