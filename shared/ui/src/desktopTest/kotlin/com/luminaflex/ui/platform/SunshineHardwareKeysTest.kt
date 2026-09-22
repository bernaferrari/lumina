package com.luminaflex.ui.platform

import com.luminaflex.engine.sunshine.SunshineInputEvent
import java.awt.event.KeyEvent
import kotlin.test.*

class SunshineHardwareKeysTest {
    @Test fun focusLossReleasesPhysicalChordInReverseOrderAndIgnoresLateReleases() {
        val events = mutableListOf<SunshineInputEvent>()
        val keys = SunshineHardwareKeys(events::add)
        keys.press(0xA2, null)
        keys.press(0x5B, null)
        keys.press(0x27, null)
        keys.releaseAll()
        keys.release(0x27)
        keys.release(0x5B)
        keys.release(0xA2)
        assertEquals(
            listOf<SunshineInputEvent>(
                SunshineInputEvent.Key(0xA2, true),
                SunshineInputEvent.Key(0x5B, true),
                SunshineInputEvent.Key(0x27, true),
                SunshineInputEvent.Key(0x27, false),
                SunshineInputEvent.Key(0x5B, false),
                SunshineInputEvent.Key(0xA2, false),
            ),
            events,
        )
    }

    @Test fun textCommitsDoNotInventPhysicalReleasesAndKeepUnicode() {
        val events = mutableListOf<SunshineInputEvent>()
        val keys = SunshineHardwareKeys(events::add)
        keys.press(65, "é")
        keys.press(65, "é")
        keys.release(65)
        keys.press(0, "🙂")
        keys.releaseAll()
        assertEquals(listOf("é", "é", "🙂").map<String, SunshineInputEvent> { SunshineInputEvent.Text(it) }, events)
    }

    @Test fun releasingShortcutModifierBeforeMainKeyDoesNotLeaveMainKeyHeld() {
        val events = mutableListOf<SunshineInputEvent>()
        val keys = SunshineHardwareKeys(events::add)
        keys.press(65, null)
        keys.press(65, "a")
        keys.release(65)
        keys.releaseAll()
        assertEquals(listOf(SunshineInputEvent.Key(65, true), SunshineInputEvent.Key(65, false), SunshineInputEvent.Text("a")), events)
    }

    @Test fun macCommandAndPunctuationUseSunshineVirtualKeyIdentities() {
        assertEquals(0x5B, sunshineVirtualKey(KeyEvent.VK_META))
        assertEquals(0x0D, sunshineVirtualKey(KeyEvent.VK_ENTER))
        assertEquals(0x2E, sunshineVirtualKey(KeyEvent.VK_DELETE))
        assertEquals(0xBD, sunshineVirtualKey(KeyEvent.VK_MINUS))
        assertEquals(0xBB, sunshineVirtualKey(KeyEvent.VK_EQUALS))
        assertEquals(0x27, sunshineVirtualKey(KeyEvent.VK_RIGHT))
        assertEquals(0, sunshineVirtualKey(KeyEvent.VK_UNDEFINED))
    }
}
