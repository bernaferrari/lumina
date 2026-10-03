package com.lumina.ui.platform

import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionHardwareInputTest {
    @Test
    fun convertsSupplementaryUnicodeCodePointsWithoutTruncatingToAChar() {
        assertEquals("🙂", typedCodePointText(0x1F642))
        assertEquals("𐍈", typedCodePointText(0x10348))
    }

    @Test
    fun keepsAccentedTextAndRejectsInvalidOrControlCodePoints() {
        assertEquals("ã", typedCodePointText('ã'.code))
        assertNull(typedCodePointText(0))
        assertNull(typedCodePointText(0xFFFF))
        assertNull(typedCodePointText(0xD800))
        assertNull(typedCodePointText('\n'.code))
        assertNull(typedCodePointText(0x11_0000))
    }

    @Test fun translatesDesktopNavigationPunctuationAndExtendedFunctionKeysToTheHostWire() {
        for ((native, wire) in listOf(
            KeyEvent.VK_ENTER to 13,
            KeyEvent.VK_DELETE to 46,
            KeyEvent.VK_INSERT to 45,
            KeyEvent.VK_MINUS to 189,
            KeyEvent.VK_EQUALS to 187,
            KeyEvent.VK_COMMA to 188,
            KeyEvent.VK_PERIOD to 190,
            KeyEvent.VK_SEMICOLON to 186,
            KeyEvent.VK_SLASH to 191,
            KeyEvent.VK_BACK_QUOTE to 192,
            KeyEvent.VK_OPEN_BRACKET to 219,
            KeyEvent.VK_BACK_SLASH to 220,
            KeyEvent.VK_CLOSE_BRACKET to 221,
            KeyEvent.VK_QUOTE to 222,
            KeyEvent.VK_F13 to 124,
            KeyEvent.VK_F24 to 135,
            KeyEvent.VK_PRINTSCREEN to 44,
            KeyEvent.VK_CONTEXT_MENU to 93,
            KeyEvent.VK_ALT_GRAPH to 165,
        )) {
            assertEquals(wire, composeKeyCode(native), "Desktop key $native must use its Windows wire identity")
        }
    }

    @Test fun physicalTypingRepeatsAndFocusLossKeepBalancedKeyOwnership() {
        val events = mutableListOf<Pair<Int, Boolean>>()
        val text = mutableListOf<String>()
        val keys = SessionDesktopKeys({ code, pressed -> events += code to pressed }, text::add)
        keys.press(17, null)
        keys.press(65, null)
        keys.release(17)
        keys.press(65, "a")
        keys.release(65)
        assertEquals(listOf(17 to true, 65 to true, 17 to false, 65 to false), events)
        assertEquals(emptyList(), text, "Ordinary typing must not spawn host text commands")
        keys.press(16, null)
        keys.press(66, "B")
        keys.releaseAll()
        keys.release(66)
        keys.release(16)
        assertEquals(listOf(16 to true, 66 to true, 66 to false, 16 to false), events.takeLast(4))
    }

    @Test fun unicodeCommitsReleaseAnEarlierPhysicalKeyBeforeChangingRoutes() {
        val events = mutableListOf<Pair<Int, Boolean>>()
        val text = mutableListOf<String>()
        val keys = SessionDesktopKeys({ code, pressed -> events += code to pressed }, text::add)
        keys.press(65, null)
        keys.press(65, "ã")
        keys.press(0, "🙂")
        keys.release(65)
        keys.releaseAll()
        assertEquals(listOf(65 to true, 65 to false), events)
        assertEquals(listOf("ã", "🙂"), text)
    }
}
