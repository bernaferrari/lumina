package com.lumina.ui.platform

import androidx.compose.ui.input.key.Key
import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SunshineHardwareInputTest {
    @Test fun modifiersMapToTheirSunshineCodes() {
        assertEquals(0xA0, sunshineVirtualKeyFor(Key.ShiftLeft))
        assertEquals(0xA0, sunshineVirtualKeyFor(Key.ShiftRight))
        assertEquals(0xA2, sunshineVirtualKeyFor(Key.CtrlLeft))
        assertEquals(0xA2, sunshineVirtualKeyFor(Key.CtrlRight))
        assertEquals(0xA4, sunshineVirtualKeyFor(Key.AltLeft))
        assertEquals(0xA4, sunshineVirtualKeyFor(Key.AltRight))
        assertEquals(0x5B, sunshineVirtualKeyFor(Key.MetaLeft))
        assertEquals(0x5B, sunshineVirtualKeyFor(Key.MetaRight))
    }

    @Test fun arrowsAndEditingKeysMatchTheDesktopTable() {
        assertEquals(0x25, sunshineVirtualKeyFor(Key.DirectionLeft))
        assertEquals(0x26, sunshineVirtualKeyFor(Key.DirectionUp))
        assertEquals(0x27, sunshineVirtualKeyFor(Key.DirectionRight))
        assertEquals(0x28, sunshineVirtualKeyFor(Key.DirectionDown))
        assertEquals(0x0D, sunshineVirtualKeyFor(Key.Enter))
        assertEquals(0x0D, sunshineVirtualKeyFor(Key.NumPadEnter))
        assertEquals(0x08, sunshineVirtualKeyFor(Key.Backspace))
        assertEquals(0x2E, sunshineVirtualKeyFor(Key.Delete))
        assertEquals(0x24, sunshineVirtualKeyFor(Key.MoveHome))
        assertEquals(0x23, sunshineVirtualKeyFor(Key.MoveEnd))
        assertEquals(0x20, sunshineVirtualKeyFor(Key.Spacebar))
    }

    @Test fun lettersAndDigitsUseTheirWindowsCodes() {
        assertEquals(0x41, sunshineVirtualKeyFor(Key.A))
        assertEquals(0x5A, sunshineVirtualKeyFor(Key.Z))
        assertEquals(0x30, sunshineVirtualKeyFor(Key.Zero))
        assertEquals(0x39, sunshineVirtualKeyFor(Key.Nine))
        assertEquals(0x31, sunshineVirtualKeyFor(Key.One))
    }

    @Test fun punctuationKeysPortTheDesktopPunctuationRow() {
        assertEquals(0xBC, sunshineVirtualKeyFor(Key.Comma))
        assertEquals(0xBE, sunshineVirtualKeyFor(Key.Period))
        assertEquals(0xBD, sunshineVirtualKeyFor(Key.Minus))
        assertEquals(0xBB, sunshineVirtualKeyFor(Key.Equals))
        assertEquals(0xBA, sunshineVirtualKeyFor(Key.Semicolon))
        assertEquals(0xBF, sunshineVirtualKeyFor(Key.Slash))
        assertEquals(0xC0, sunshineVirtualKeyFor(Key.Grave))
        assertEquals(0xDB, sunshineVirtualKeyFor(Key.LeftBracket))
        assertEquals(0xDC, sunshineVirtualKeyFor(Key.Backslash))
        assertEquals(0xDD, sunshineVirtualKeyFor(Key.RightBracket))
        assertEquals(0xDE, sunshineVirtualKeyFor(Key.Apostrophe))
    }

    @Test fun unmappedKeysReportZeroInsteadOfGuessing() {
        assertEquals(0, sunshineVirtualKeyFor(Key.CapsLock))
        assertEquals(0, sunshineVirtualKeyFor(Key.PrintScreen))
    }

    @Test fun printablePressesCommitTextAndTheirReleaseSendsNothing() {
        val events = mutableListOf<SunshineInputEvent>()
        val keys = SunshineHardwareKeyTracker { events.add(it) }
        keys.press(sunshineVirtualKeyFor(Key.A), sunshineTypedText('a'.code))
        keys.press(sunshineVirtualKeyFor(Key.Z), sunshineTypedText('z'.code))
        keys.release(sunshineVirtualKeyFor(Key.A))
        assertEquals(listOf<SunshineInputEvent>(SunshineInputEvent.Text("a"), SunshineInputEvent.Text("z")), events)
    }

    @Test fun keyPressesEmitBalancedDownAndUp() {
        val events = mutableListOf<SunshineInputEvent>()
        val keys = SunshineHardwareKeyTracker { events.add(it) }
        keys.press(sunshineVirtualKeyFor(Key.Enter), null)
        keys.press(sunshineVirtualKeyFor(Key.CtrlLeft), null)
        keys.release(sunshineVirtualKeyFor(Key.CtrlLeft))
        keys.release(sunshineVirtualKeyFor(Key.Enter))
        assertEquals(
            listOf<SunshineInputEvent>(
                SunshineInputEvent.Key(0x0D, true),
                SunshineInputEvent.Key(0xA2, true),
                SunshineInputEvent.Key(0xA2, false),
                SunshineInputEvent.Key(0x0D, false),
            ),
            events,
        )
    }

    @Test fun unmappedKeyWithNoTextSendsNothing() {
        val events = mutableListOf<SunshineInputEvent>()
        val keys = SunshineHardwareKeyTracker { events.add(it) }
        keys.press(sunshineVirtualKeyFor(Key.CapsLock), null)
        keys.release(sunshineVirtualKeyFor(Key.CapsLock))
        assertTrue(events.isEmpty())
    }

    @Test fun releaseAllEmitsUpForHeldKeysInReverseOrder() {
        val events = mutableListOf<SunshineInputEvent>()
        val keys = SunshineHardwareKeyTracker { events.add(it) }
        keys.press(0xA2, null)
        keys.press(0x41, null)
        keys.releaseAll()
        assertEquals(
            listOf<SunshineInputEvent>(
                SunshineInputEvent.Key(0xA2, true),
                SunshineInputEvent.Key(0x41, true),
                SunshineInputEvent.Key(0x41, false),
                SunshineInputEvent.Key(0xA2, false),
            ),
            events,
        )
    }

    @Test fun typedTextAcceptsPrintableCodePointsAndRejectsControlAndSurrogates() {
        assertEquals("a", sunshineTypedText('a'.code))
        assertEquals(" ", sunshineTypedText(' '.code))
        assertEquals("é", sunshineTypedText(0xE9))
        assertEquals("🙂", sunshineTypedText(0x1F642))
        assertNull(sunshineTypedText(0x08))
        assertNull(sunshineTypedText(0x1B))
        assertNull(sunshineTypedText(0x7F))
        assertNull(sunshineTypedText(0xD800))
        assertNull(sunshineTypedText(0xDFFF))
        assertNull(sunshineTypedText(0xFFFF))
        assertNull(sunshineTypedText(0x110000))
    }
}
