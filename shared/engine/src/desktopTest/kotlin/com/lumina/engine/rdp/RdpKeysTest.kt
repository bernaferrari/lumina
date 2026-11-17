package com.lumina.engine.rdp

import kotlin.test.Test
import kotlin.test.assertEquals

class RdpKeysTest {
    @Test
    fun toolbarAndPhysicalKeysUseRdpScanCodes() {
        val examples = mapOf(
            0x0D to 0x1C,
            0x1B to 0x01,
            0x25 to 0xE04B,
            0x2E to 0xE053,
            0x41 to 0x1E,
            0x56 to 0x2F,
            0xA3 to 0xE01D,
        )
        assertEquals(examples, examples.keys.associateWith(::rdpScanCode))
    }
}
