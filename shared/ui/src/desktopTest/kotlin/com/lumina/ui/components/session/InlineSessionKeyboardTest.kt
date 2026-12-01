package com.lumina.ui.components.session

import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.components.VncKeySym
import kotlin.test.Test
import kotlin.test.assertEquals

class InlineSessionKeyboardTest {
    @Test
    fun vncCtrlAUsesGenericControlAndLowercaseKeysym() {
        val adapted = inlineKeyboardBatch(streamKeyChord(65, setOf(17)), vncSession = true)
        assertEquals(
            listOf(
                SunshineInputEvent.Key(VncKeySym.CONTROL, true),
                SunshineInputEvent.Key(97, true),
                SunshineInputEvent.Key(97, false),
                SunshineInputEvent.Key(VncKeySym.CONTROL, false),
            ),
            adapted,
        )
    }

    @Test
    fun vncCtrlTabUsesX11TabKeysym() {
        val adapted = inlineKeyboardBatch(streamKeyChord(9, setOf(17)), vncSession = true)
        assertEquals(
            listOf(
                SunshineInputEvent.Key(VncKeySym.CONTROL, true),
                SunshineInputEvent.Key(VncKeySym.TAB, true),
                SunshineInputEvent.Key(VncKeySym.TAB, false),
                SunshineInputEvent.Key(VncKeySym.CONTROL, false),
            ),
            adapted,
        )
    }

    @Test
    fun vncFunctionAndDeleteUseX11Keysyms() {
        assertEquals(
            listOf(
                SunshineInputEvent.Key(VncKeySym.F1, true),
                SunshineInputEvent.Key(VncKeySym.F1, false),
            ),
            inlineKeyboardBatch(streamKeyChord(112), vncSession = true),
        )
        assertEquals(
            listOf(
                SunshineInputEvent.Key(VncKeySym.DELETE, true),
                SunshineInputEvent.Key(VncKeySym.DELETE, false),
            ),
            inlineKeyboardBatch(streamKeyChord(46), vncSession = true),
        )
    }

    @Test
    fun vncTextEventsPassThroughUnchanged() {
        val text = listOf(SunshineInputEvent.Text("already composed text"))
        assertEquals(text, inlineKeyboardBatch(text, vncSession = true))
    }

    @Test
    fun gliffBatchesPassThroughUnchanged() {
        val chord = streamKeyChord(65, setOf(17))
        assertEquals(chord, inlineKeyboardBatch(chord, vncSession = false))
    }
}
