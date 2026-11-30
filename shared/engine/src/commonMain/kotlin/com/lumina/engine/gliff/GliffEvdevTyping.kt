package com.lumina.engine.gliff

import com.lumina.engine.platform.GliffNativeConnection

internal data class EvdevKeystroke(val code: Int, val shift: Boolean = false)

/**
 * Pure US-QWERTY ASCII-to-evdev keyboard mapping for Gliff sessions.
 *
 * Gliff's input channel carries physical Linux evdev keycodes rather than Unicode text events.
 * Printable ASCII (`0x20..0x7E`), `'\n'`, and `'\t'` are dispatched directly as keystrokes so
 * normal typing and terminal input never overwrite the remote clipboard. Non-ASCII text,
 * unmapped control characters, and bulk payloads exceeding [MAX_TYPED_TEXT_LENGTH] fall back to
 * [pasteText], which replaces the remote clipboard and synthesizes evdev Ctrl+V.
 */
internal object GliffEvdevTyping {
    const val KEY_TAB = 15
    const val KEY_ENTER = 28
    const val KEY_LEFTCTRL = 29
    const val KEY_LEFTSHIFT = 42
    const val KEY_V = 47
    const val KEY_SPACE = 57

    /**
     * Upper bound for key-by-key typing before falling back to clipboard paste so multi-kilobyte
     * payloads do not stall behind thousands of sequential SSH key events.
     */
    const val MAX_TYPED_TEXT_LENGTH = 512

    fun keystrokeFor(char: Char): EvdevKeystroke? = when (char) {
        in 'a'..'z' -> EvdevKeystroke(letterEvdevCodes[char - 'a'])
        in 'A'..'Z' -> EvdevKeystroke(letterEvdevCodes[char - 'A'], shift = true)
        '0' -> EvdevKeystroke(11)
        in '1'..'9' -> EvdevKeystroke(char.code - '1'.code + 2)
        ' ' -> EvdevKeystroke(KEY_SPACE)
        '\n' -> EvdevKeystroke(KEY_ENTER)
        '\t' -> EvdevKeystroke(KEY_TAB)
        '-' -> EvdevKeystroke(12)
        '=' -> EvdevKeystroke(13)
        '[' -> EvdevKeystroke(26)
        ']' -> EvdevKeystroke(27)
        ';' -> EvdevKeystroke(39)
        '\'' -> EvdevKeystroke(40)
        '`' -> EvdevKeystroke(41)
        '\\' -> EvdevKeystroke(43)
        ',' -> EvdevKeystroke(51)
        '.' -> EvdevKeystroke(52)
        '/' -> EvdevKeystroke(53)
        '!' -> EvdevKeystroke(2, shift = true)
        '@' -> EvdevKeystroke(3, shift = true)
        '#' -> EvdevKeystroke(4, shift = true)
        '$' -> EvdevKeystroke(5, shift = true)
        '%' -> EvdevKeystroke(6, shift = true)
        '^' -> EvdevKeystroke(7, shift = true)
        '&' -> EvdevKeystroke(8, shift = true)
        '*' -> EvdevKeystroke(9, shift = true)
        '(' -> EvdevKeystroke(10, shift = true)
        ')' -> EvdevKeystroke(11, shift = true)
        '_' -> EvdevKeystroke(12, shift = true)
        '+' -> EvdevKeystroke(13, shift = true)
        '{' -> EvdevKeystroke(26, shift = true)
        '}' -> EvdevKeystroke(27, shift = true)
        ':' -> EvdevKeystroke(39, shift = true)
        '"' -> EvdevKeystroke(40, shift = true)
        '~' -> EvdevKeystroke(41, shift = true)
        '|' -> EvdevKeystroke(43, shift = true)
        '<' -> EvdevKeystroke(51, shift = true)
        '>' -> EvdevKeystroke(52, shift = true)
        '?' -> EvdevKeystroke(53, shift = true)
        else -> null
    }

    fun canTypeAsKeystrokes(text: String): Boolean = text.length <= MAX_TYPED_TEXT_LENGTH && text.all { keystrokeFor(it) != null }

    fun typeText(connection: GliffNativeConnection, text: String) {
        if (text.isEmpty()) return
        if (!canTypeAsKeystrokes(text)) {
            pasteText(connection, text)
            return
        }
        for (char in text) {
            val stroke = requireNotNull(keystrokeFor(char))
            stroke(connection, stroke.code, if (stroke.shift) KEY_LEFTSHIFT else null)
        }
    }

    private fun stroke(connection: GliffNativeConnection, code: Int, modifier: Int? = null) {
        if (modifier != null) connection.key(modifier, true)
        try {
            connection.key(code, true)
            connection.key(code, false)
        } finally {
            if (modifier != null) connection.key(modifier, false)
        }
    }

    /**
     * Explicit paste via remote clipboard + evdev LeftCtrl+V. Overwrites the remote clipboard and
     * assumes the focused application accepts Ctrl+V.
     */
    fun pasteText(connection: GliffNativeConnection, text: String) {
        connection.clipboardText(text)
        stroke(connection, KEY_V, KEY_LEFTCTRL)
    }
}

/**
 * Maps Windows virtual-key codes emitted by the viewer to Linux evdev keycodes.
 */
internal fun windowsKeyToEvdev(code: Int): Int? = when (code) {
    in 0x41..0x5A -> letterEvdevCodes[code - 0x41]
    in 0x31..0x39 -> code - 0x2F
    0x30 -> 11
    in 0x60..0x69 -> keypadEvdevCodes[code - 0x60]
    in 0x70..0x79 -> code - 0x35
    0x7A -> 87
    0x7B -> 88
    in 0x7C..0x87 -> code + 59
    0x08 -> 14
    0x09 -> 15
    0x0D -> 28
    0x10, 0xA0 -> 42
    0xA1 -> 54
    0x11, 0xA2 -> 29
    0xA3 -> 97
    0x12, 0xA4 -> 56
    0xA5 -> 100
    0x13 -> 119
    0x14 -> 58
    0x1B -> 1
    0x20 -> 57
    0x21 -> 104
    0x22 -> 109
    0x23 -> 107
    0x24 -> 102
    0x25 -> 105
    0x26 -> 103
    0x27 -> 106
    0x28 -> 108
    0x2C -> 99
    0x2D -> 110
    0x2E -> 111
    0x5B -> 125
    0x5C -> 126
    0x5D -> 127
    0x6A -> 55
    0x6B -> 78
    0x6D -> 74
    0x6E -> 83
    0x6F -> 98
    0x90 -> 69
    0x91 -> 70
    0xAD -> 113
    0xAE -> 114
    0xAF -> 115
    0xB0 -> 163
    0xB1 -> 165
    0xB2 -> 166
    0xB3 -> 164
    0xBA -> 39
    0xBB -> 13
    0xBC -> 51
    0xBD -> 12
    0xBE -> 52
    0xBF -> 53
    0xC0 -> 41
    0xDB -> 26
    0xDC -> 43
    0xDD -> 27
    0xDE -> 40
    0xE2 -> 86
    else -> null
}

private val letterEvdevCodes = intArrayOf(
    30, 48, 46, 32, 18, 33, 34, 35, 23, 36, 37, 38, 50,
    49, 24, 25, 16, 19, 31, 20, 22, 47, 17, 45, 21, 44,
)

private val keypadEvdevCodes = intArrayOf(82, 79, 80, 81, 75, 76, 77, 71, 72, 73)
