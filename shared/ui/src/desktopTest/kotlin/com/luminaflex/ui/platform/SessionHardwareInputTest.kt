package com.luminaflex.ui.platform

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
}
