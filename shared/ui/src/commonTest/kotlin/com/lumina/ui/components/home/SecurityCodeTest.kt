package com.lumina.ui.components.home

import com.lumina.ui.components.session.spokenSecurityCode
import kotlin.test.Test
import kotlin.test.assertEquals

class SecurityCodeTest {
    @Test
    fun comparisonRetains64Bits() {
        // SHA-256 of "certificate", also checked by the host access-request tests.
        assertEquals("03D6 6DD0 8800 0000", formatFingerprint("03d66dd088" + "0".repeat(54)))
    }

    @Test
    fun leadingZeroesRemainVisible() {
        assertEquals("0000 0000 0100 0000", formatFingerprint("0000000001" + "0".repeat(54)))
    }

    @Test
    fun askToConnectCodeIsReadDigitByDigit() {
        // The baseline vector in shared/test-vectors/access-sas.json, as the engine formats it.
        assertEquals("0 7 5 7 8 0", spokenSecurityCode("075 780"))
    }
}
