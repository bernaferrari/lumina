package com.luminaflex.ui.components.session

import com.luminaflex.engine.sunshine.SunshineInputEvent
import kotlin.test.Test
import kotlin.test.assertEquals

class CompanionStreamKeyboardTest {
    @Test fun sendingTextPreservesUnicodeAndDoesNotPressEnter() {
        val text = "Olá 世界 🙂"
        assertEquals(listOf(SunshineInputEvent.Text(text)), streamTextSubmission(text))
        assertEquals(listOf(SunshineInputEvent.Text(" ")), streamTextSubmission(" "))
    }

    @Test fun emptySubmissionPressesAndReleasesEnter() {
        assertEquals(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false)), streamTextSubmission(""))
        assertEquals(listOf(SunshineInputEvent.Key(0x08, true), SunshineInputEvent.Key(0x08, false)), streamKeyChord(0x08))
    }
}
