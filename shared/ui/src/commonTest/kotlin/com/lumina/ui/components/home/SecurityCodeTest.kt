package com.lumina.ui.components.home

import kotlin.test.Test
import kotlin.test.assertEquals

class SecurityCodeTest {
    @Test
    fun sixDigitsMatchTheHostAndBar() {
        // SHA-256 of "certificate", also checked by the host access-request tests.
        assertEquals("422 920", formatFingerprint("03d66dd088" + "0".repeat(54)))
    }

    @Test
    fun leadingZeroesRemainVisible() {
        assertEquals("000 001", formatFingerprint("0000000001" + "0".repeat(54)))
    }
}
