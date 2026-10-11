package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import com.lumina.engine.sunshine.SunshineInputEvent

/** Hardware input belongs to the focused remote surface, never the surrounding tools. */
@Composable
expect fun Modifier.sunshineHardwareInput(enabled: Boolean, targetKey: Any?, onInput: (SunshineInputEvent) -> Unit): Modifier

/**
 * Compose [Key] to the Sunshine/Windows virtual-key code the host expects, ported from the
 * desktop actual's native-code table (SunshineHardwareInput.desktop.kt) — Compose Key values
 * are common, so touch platforms without AWT keycodes share the exact mapping. 0 = unmapped.
 */
internal fun sunshineVirtualKeyFor(key: Key): Int = when (key) {
    Key.ShiftLeft, Key.ShiftRight -> 0xA0
    Key.CtrlLeft, Key.CtrlRight -> 0xA2
    Key.AltLeft, Key.AltRight -> 0xA4
    Key.MetaLeft, Key.MetaRight -> 0x5B
    Key.Enter, Key.NumPadEnter -> 0x0D
    Key.Backspace -> 0x08
    Key.Tab -> 0x09
    Key.Spacebar -> 0x20
    Key.Escape -> 0x1B
    Key.Delete -> 0x2E
    Key.Insert -> 0x2D
    Key.MoveHome -> 0x24
    Key.MoveEnd -> 0x23
    Key.PageUp -> 0x21
    Key.PageDown -> 0x22
    Key.DirectionLeft -> 0x25
    Key.DirectionUp -> 0x26
    Key.DirectionRight -> 0x27
    Key.DirectionDown -> 0x28
    Key.Comma -> 0xBC
    Key.Period -> 0xBE
    Key.Minus -> 0xBD
    Key.Equals -> 0xBB
    Key.Semicolon -> 0xBA
    Key.Slash -> 0xBF
    Key.Grave -> 0xC0
    Key.LeftBracket -> 0xDB
    Key.Backslash -> 0xDC
    Key.RightBracket -> 0xDD
    Key.Apostrophe -> 0xDE
    Key.A -> 0x41
    Key.B -> 0x42
    Key.C -> 0x43
    Key.D -> 0x44
    Key.E -> 0x45
    Key.F -> 0x46
    Key.G -> 0x47
    Key.H -> 0x48
    Key.I -> 0x49
    Key.J -> 0x4A
    Key.K -> 0x4B
    Key.L -> 0x4C
    Key.M -> 0x4D
    Key.N -> 0x4E
    Key.O -> 0x4F
    Key.P -> 0x50
    Key.Q -> 0x51
    Key.R -> 0x52
    Key.S -> 0x53
    Key.T -> 0x54
    Key.U -> 0x55
    Key.V -> 0x56
    Key.W -> 0x57
    Key.X -> 0x58
    Key.Y -> 0x59
    Key.Z -> 0x5A
    Key.Zero -> 0x30
    Key.One -> 0x31
    Key.Two -> 0x32
    Key.Three -> 0x33
    Key.Four -> 0x34
    Key.Five -> 0x35
    Key.Six -> 0x36
    Key.Seven -> 0x37
    Key.Eight -> 0x38
    Key.Nine -> 0x39
    Key.F1 -> 0x70
    Key.F2 -> 0x71
    Key.F3 -> 0x72
    Key.F4 -> 0x73
    Key.F5 -> 0x74
    Key.F6 -> 0x75
    Key.F7 -> 0x76
    Key.F8 -> 0x77
    Key.F9 -> 0x78
    Key.F10 -> 0x79
    Key.F11 -> 0x7A
    Key.F12 -> 0x7B
    else -> 0
}

/**
 * One hardware key press as text when it is an unmodified printable code point — mirroring
 * the desktop's typedCodePointText: control characters, surrogate halves, and U+FFFF are
 * keys, not text. Null = not a text press.
 */
internal fun sunshineTypedText(codePoint: Int): String? = when {
    codePoint < 0x20 -> null
    codePoint in 0x7F..0x9F -> null
    codePoint == 0xFFFF -> null
    codePoint in 0xD800..0xDFFF -> null
    codePoint > 0x10FFFF -> null
    else -> buildString {
        if (codePoint < 0x10000) {
            append(codePoint.toChar())
        } else {
            val offset = codePoint - 0x10000
            append(((offset ushr 10) + 0xD800).toChar())
            append(((offset and 0x3FF) + 0xDC00).toChar())
        }
    }
}

/**
 * Physical key state for one remote target, mirroring the desktop's SunshineHardwareKeys:
 * a key pressed as text emits Text (and no Key), and its release emits nothing; a key
 * pressed as a key emits Key down/up. A changed target gets a fresh tracker, so it never
 * inherits keys held for its predecessor.
 */
internal class SunshineHardwareKeyTracker(private val send: (SunshineInputEvent) -> Unit) {
    private val held = linkedSetOf<Int>()
    private val textKeys = mutableSetOf<Int>()

    fun press(code: Int, text: String?) {
        if (text != null) {
            if (held.remove(code)) send(SunshineInputEvent.Key(code, false))
            textKeys.add(code)
            send(SunshineInputEvent.Text(text))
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
