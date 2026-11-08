package com.lumina.ui.security

import kotlin.test.Test
import kotlin.test.assertEquals

class PinEntryTest {
    @Test fun decimalKeyboardAndPastedPinsUseAsciiKeypadDigits() {
        assertEquals("123456", normalizePinEntry("١٢٣４５６"))
        assertEquals("1234", normalizePinEntry("1 2-3x4"))
        assertEquals("123456789012", normalizePinEntry("1234567890123"))
    }
}
