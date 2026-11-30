package com.lumina.engine.gliff

import com.lumina.engine.platform.GliffNativeConnection
import com.lumina.engine.platform.GliffNativeEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GliffEvdevTypingTest {
    private data class KeyEvent(val code: Int, val pressed: Boolean)

    private class RecordingGliffConnection : GliffNativeConnection {
        val keys = mutableListOf<KeyEvent>()
        val clipboardTexts = mutableListOf<String>()

        override fun poll(): GliffNativeEvent? = null
        var failOnKeyDown: Int? = null

        override fun key(code: Int, pressed: Boolean) {
            if (pressed && code == failOnKeyDown) throw IllegalStateException("native connection lost")
            keys += KeyEvent(code, pressed)
        }
        override fun pointer(x: Double, y: Double) = Unit
        override fun button(button: Int, pressed: Boolean) = Unit
        override fun scroll(horizontal: Boolean, value: Double) = Unit
        override fun acknowledge(frameId: Long, decodedAtMs: Long) = Unit
        override fun requestKeyframe() = Unit
        override fun clipboardText(text: String) {
            clipboardTexts += text
        }
        override fun clipboardImage(mime: String, data: ByteArray) = Unit
        override fun close() = Unit
    }

    @Test
    fun mapsEveryPrintableAsciiCharacterPlusNewlineAndTabUniquely() {
        val chars = (0x20..0x7E).map { it.toChar() } + listOf('\n', '\t')
        val seen = mutableMapOf<EvdevKeystroke, Char>()

        for (char in chars) {
            val stroke = assertNotNull(GliffEvdevTyping.keystrokeFor(char), "Missing mapping for '$char' (0x${char.code.toString(16)})")
            val previous = seen.put(stroke, char)
            assertNull(previous, "Duplicate evdev keystroke $stroke for '$previous' and '$char'")
        }
        assertEquals(97, seen.size)
    }

    @Test
    fun lowercaseAndDigitsTypeWithoutShiftOrClipboard() {
        val connection = RecordingGliffConnection()

        GliffEvdevTyping.typeText(connection, "az09")

        assertTrue(connection.clipboardTexts.isEmpty())
        assertEquals(
            listOf(
                KeyEvent(30, true),
                KeyEvent(30, false), // a
                KeyEvent(44, true),
                KeyEvent(44, false), // z
                KeyEvent(11, true),
                KeyEvent(11, false), // 0
                KeyEvent(10, true),
                KeyEvent(10, false), // 9
            ),
            connection.keys,
        )
    }

    @Test
    fun uppercaseWrapsEachKeyWithLeftShiftPressAndRelease() {
        val connection = RecordingGliffConnection()

        GliffEvdevTyping.typeText(connection, "Az")

        assertTrue(connection.clipboardTexts.isEmpty())
        assertEquals(
            listOf(
                KeyEvent(GliffEvdevTyping.KEY_LEFTSHIFT, true),
                KeyEvent(30, true),
                KeyEvent(30, false),
                KeyEvent(GliffEvdevTyping.KEY_LEFTSHIFT, false),
                KeyEvent(44, true),
                KeyEvent(44, false),
            ),
            connection.keys,
        )
    }

    @Test
    fun unshiftedPunctuationMapsToUsQwertyEvdevKeys() {
        val expected = mapOf(
            '-' to 12,
            '=' to 13,
            '[' to 26,
            ']' to 27,
            ';' to 39,
            '\'' to 40,
            '`' to 41,
            '\\' to 43,
            ',' to 51,
            '.' to 52,
            '/' to 53,
        )

        for ((char, evdev) in expected) {
            assertEquals(EvdevKeystroke(evdev, shift = false), GliffEvdevTyping.keystrokeFor(char), "Char '$char'")
        }

        val connection = RecordingGliffConnection()
        GliffEvdevTyping.typeText(connection, "-=[];'`\\,./")
        assertTrue(connection.clipboardTexts.isEmpty())
        assertTrue(connection.keys.none { it.code == GliffEvdevTyping.KEY_LEFTSHIFT })
        assertEquals(expected.size * 2, connection.keys.size)
    }

    @Test
    fun shiftedPunctuationMapsWithShiftToUsQwertyEvdevKeys() {
        val expected = mapOf(
            '!' to 2,
            '@' to 3,
            '#' to 4,
            '$' to 5,
            '%' to 6,
            '^' to 7,
            '&' to 8,
            '*' to 9,
            '(' to 10,
            ')' to 11,
            '_' to 12,
            '+' to 13,
            '{' to 26,
            '}' to 27,
            ':' to 39,
            '"' to 40,
            '~' to 41,
            '|' to 43,
            '<' to 51,
            '>' to 52,
            '?' to 53,
        )

        for ((char, evdev) in expected) {
            assertEquals(EvdevKeystroke(evdev, shift = true), GliffEvdevTyping.keystrokeFor(char), "Char '$char'")
        }

        val connection = RecordingGliffConnection()
        GliffEvdevTyping.typeText(connection, "!~")
        assertTrue(connection.clipboardTexts.isEmpty())
        assertEquals(
            listOf(
                KeyEvent(GliffEvdevTyping.KEY_LEFTSHIFT, true),
                KeyEvent(2, true),
                KeyEvent(2, false),
                KeyEvent(GliffEvdevTyping.KEY_LEFTSHIFT, false),
                KeyEvent(GliffEvdevTyping.KEY_LEFTSHIFT, true),
                KeyEvent(41, true),
                KeyEvent(41, false),
                KeyEvent(GliffEvdevTyping.KEY_LEFTSHIFT, false),
            ),
            connection.keys,
        )
    }

    @Test
    fun spaceNewlineAndTabMapWithoutShift() {
        val connection = RecordingGliffConnection()

        GliffEvdevTyping.typeText(connection, " \n\t")

        assertTrue(connection.clipboardTexts.isEmpty())
        assertEquals(
            listOf(
                KeyEvent(GliffEvdevTyping.KEY_SPACE, true),
                KeyEvent(GliffEvdevTyping.KEY_SPACE, false),
                KeyEvent(GliffEvdevTyping.KEY_ENTER, true),
                KeyEvent(GliffEvdevTyping.KEY_ENTER, false),
                KeyEvent(GliffEvdevTyping.KEY_TAB, true),
                KeyEvent(GliffEvdevTyping.KEY_TAB, false),
            ),
            connection.keys,
        )
    }

    @Test
    fun emptyStringIsNoOp() {
        val connection = RecordingGliffConnection()

        GliffEvdevTyping.typeText(connection, "")

        assertTrue(connection.clipboardTexts.isEmpty())
        assertTrue(connection.keys.isEmpty())
    }

    @Test
    fun mixedAsciiStringLongerThanSixteenCharsTypesWithoutClobberingClipboard() {
        val text = "Hello, World! ssh user@host:~/src/app_v2.kt\n\tval x = 42;"
        assertTrue(text.length > 16)
        assertTrue(GliffEvdevTyping.canTypeAsKeystrokes(text))

        val connection = RecordingGliffConnection()
        GliffEvdevTyping.typeText(connection, text)

        assertTrue(connection.clipboardTexts.isEmpty())
        val expectedEventCount = text.sumOf { if (GliffEvdevTyping.keystrokeFor(it)!!.shift) 4 else 2 }
        assertEquals(expectedEventCount, connection.keys.size)
    }

    @Test
    fun nonAsciiAndUnmappedControlCharsFallBackToClipboardPaste() {
        val samples = listOf("café", "hello 世界", "hi 😀", "line1\r\nline2")
        for (sample in samples) {
            assertFalse(GliffEvdevTyping.canTypeAsKeystrokes(sample), "Expected paste fallback for $sample")
            val connection = RecordingGliffConnection()

            GliffEvdevTyping.typeText(connection, sample)

            assertEquals(listOf(sample), connection.clipboardTexts)
            assertEquals(
                listOf(
                    KeyEvent(GliffEvdevTyping.KEY_LEFTCTRL, true),
                    KeyEvent(GliffEvdevTyping.KEY_V, true),
                    KeyEvent(GliffEvdevTyping.KEY_V, false),
                    KeyEvent(GliffEvdevTyping.KEY_LEFTCTRL, false),
                ),
                connection.keys,
            )
        }
    }

    @Test
    fun bulkAsciiBoundaryTypesUpToMaxAndPastesAboveMax() {
        val atLimit = "a".repeat(GliffEvdevTyping.MAX_TYPED_TEXT_LENGTH)
        val atLimitConnection = RecordingGliffConnection()
        GliffEvdevTyping.typeText(atLimitConnection, atLimit)
        assertTrue(atLimitConnection.clipboardTexts.isEmpty())
        assertEquals(GliffEvdevTyping.MAX_TYPED_TEXT_LENGTH * 2, atLimitConnection.keys.size)

        val aboveLimit = "a".repeat(GliffEvdevTyping.MAX_TYPED_TEXT_LENGTH + 1)
        val aboveLimitConnection = RecordingGliffConnection()
        GliffEvdevTyping.typeText(aboveLimitConnection, aboveLimit)
        assertEquals(listOf(aboveLimit), aboveLimitConnection.clipboardTexts)
        assertEquals(
            listOf(
                KeyEvent(GliffEvdevTyping.KEY_LEFTCTRL, true),
                KeyEvent(GliffEvdevTyping.KEY_V, true),
                KeyEvent(GliffEvdevTyping.KEY_V, false),
                KeyEvent(GliffEvdevTyping.KEY_LEFTCTRL, false),
            ),
            aboveLimitConnection.keys,
        )
    }

    @Test
    fun explicitPasteTextAlwaysUsesClipboardAndCtrlV() {
        val connection = RecordingGliffConnection()

        GliffEvdevTyping.pasteText(connection, "abc")

        assertEquals(listOf("abc"), connection.clipboardTexts)
        assertEquals(
            listOf(
                KeyEvent(GliffEvdevTyping.KEY_LEFTCTRL, true),
                KeyEvent(GliffEvdevTyping.KEY_V, true),
                KeyEvent(GliffEvdevTyping.KEY_V, false),
                KeyEvent(GliffEvdevTyping.KEY_LEFTCTRL, false),
            ),
            connection.keys,
        )
    }

    @Test
    fun uppercaseInnerKeyFailureReleasesShiftWithoutRecordingHeldKeys() {
        val connection = RecordingGliffConnection()
        connection.failOnKeyDown = 30

        val failure = assertFailsWith<IllegalStateException> {
            GliffEvdevTyping.typeText(connection, "A")
        }

        assertEquals("native connection lost", failure.message)
        assertEquals(
            listOf(
                KeyEvent(GliffEvdevTyping.KEY_LEFTSHIFT, true),
                KeyEvent(GliffEvdevTyping.KEY_LEFTSHIFT, false),
            ),
            connection.keys,
        )
    }

    @Test
    fun pasteInnerKeyFailureReleasesCtrlWithoutRecordingHeldKeys() {
        val connection = RecordingGliffConnection()
        connection.failOnKeyDown = GliffEvdevTyping.KEY_V

        val failure = assertFailsWith<IllegalStateException> {
            GliffEvdevTyping.pasteText(connection, "abc")
        }

        assertEquals("native connection lost", failure.message)
        assertEquals(listOf("abc"), connection.clipboardTexts)
        assertEquals(
            listOf(
                KeyEvent(GliffEvdevTyping.KEY_LEFTCTRL, true),
                KeyEvent(GliffEvdevTyping.KEY_LEFTCTRL, false),
            ),
            connection.keys,
        )
    }

    @Test
    fun windowsKeyToEvdevCoversNavigationPunctuationLocksNumpadFunctionAndMediaKeys() {
        val expected = mapOf(
            // Modifiers
            0x10 to 42, // VK_SHIFT -> KEY_LEFTSHIFT
            0xA0 to 42, // VK_LSHIFT -> KEY_LEFTSHIFT
            0xA1 to 54, // VK_RSHIFT -> KEY_RIGHTSHIFT
            0x11 to 29, // VK_CONTROL -> KEY_LEFTCTRL
            0xA2 to 29, // VK_LCONTROL -> KEY_LEFTCTRL
            0xA3 to 97, // VK_RCONTROL -> KEY_RIGHTCTRL
            0x12 to 56, // VK_MENU -> KEY_LEFTALT
            0xA4 to 56, // VK_LMENU -> KEY_LEFTALT
            0xA5 to 100, // VK_RMENU -> KEY_RIGHTALT
            0x5B to 125, // VK_LWIN -> KEY_LEFTMETA
            0x5C to 126, // VK_RWIN -> KEY_RIGHTMETA
            0x5D to 127, // VK_APPS -> KEY_COMPOSE
            // Navigation & system keys
            0x08 to 14, // Backspace
            0x09 to 15, // Tab
            0x0D to 28, // Enter
            0x13 to 119, // Pause
            0x14 to 58, // CapsLock
            0x1B to 1, // Escape
            0x20 to 57, // Space
            0x21 to 104, // PageUp
            0x22 to 109, // PageDown
            0x23 to 107, // End
            0x24 to 102, // Home
            0x25 to 105, // Left
            0x26 to 103, // Up
            0x27 to 106, // Right
            0x28 to 108, // Down
            0x2C to 99, // PrintScreen (KEY_SYSRQ)
            0x2D to 110, // Insert
            0x2E to 111, // Delete
            0x90 to 69, // NumLock
            0x91 to 70, // ScrollLock
            // Numpad
            0x60 to 82, // KP0
            0x61 to 79, // KP1
            0x65 to 76, // KP5
            0x69 to 73, // KP9
            0x6A to 55, // KP*
            0x6B to 78, // KP+
            0x6D to 74, // KP-
            0x6E to 83, // KP.
            0x6F to 98, // KP/
            // Function keys
            0x70 to 59, // F1
            0x79 to 68, // F10
            0x7A to 87, // F11
            0x7B to 88, // F12
            0x7C to 183, // F13
            0x87 to 194, // F24
            // Media & volume keys
            0xAD to 113, // Mute
            0xAE to 114, // VolumeDown
            0xAF to 115, // VolumeUp
            0xB0 to 163, // NextSong
            0xB1 to 165, // PreviousSong
            0xB2 to 166, // StopCD
            0xB3 to 164, // PlayPause
            // OEM punctuation
            0xBA to 39, // ;
            0xBB to 13, // =
            0xBC to 51, // ,
            0xBD to 12, // -
            0xBE to 52, // .
            0xBF to 53, // /
            0xC0 to 41, // `
            0xDB to 26, // [
            0xDC to 43, // \
            0xDD to 27, // ]
            0xDE to 40, // '
            0xE2 to 86, // ISO 102nd
        )

        for ((vk, evdev) in expected) {
            assertEquals(evdev, windowsKeyToEvdev(vk), "VK 0x${vk.toString(16)}")
        }
        assertNull(windowsKeyToEvdev(0))
        assertNull(windowsKeyToEvdev(0xFFFF))
    }
}
