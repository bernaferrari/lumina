package com.luminaflex.network

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WakeOnLanTest {
    @Test
    fun buildMagicPacket_hasExpectedLayout() {
        val packet = WakeOnLan.buildMagicPacket("aa:bb:cc:dd:ee:ff")
        assertEquals(102, packet.size)
        repeat(6) { assertEquals(0xFF.toByte(), packet[it]) }
        repeat(16) { index ->
            val offset = 6 + index * 6
            assertEquals(0xAA.toByte(), packet[offset])
            assertEquals(0xFF.toByte(), packet[offset + 5])
        }
    }

    @Test
    fun acceptsCommonMacSeparators() {
        // dash- and dot-separated forms normalize to the same bytes.
        val colon = WakeOnLan.buildMagicPacket("aa:bb:cc:dd:ee:ff")
        val dashed = WakeOnLan.buildMagicPacket("AA-BB-CC-DD-EE-FF")
        val dotted = WakeOnLan.buildMagicPacket("aa.bb.cc.dd.ee.ff")
        assertTrue(colon.contentEquals(dashed))
        assertTrue(colon.contentEquals(dotted))
    }

    @Test
    fun rejectsOversizedOctetInsteadOfTruncating() {
        // "1ff" previously parsed to 0xff via silent truncation; it must now be rejected.
        assertFailsWith<IllegalArgumentException> {
            WakeOnLan.buildMagicPacket("1ff:bb:cc:dd:ee:ff")
        }
    }

    @Test
    fun rejectsNonHexOctet() {
        assertFailsWith<IllegalArgumentException> {
            WakeOnLan.buildMagicPacket("zz:bb:cc:dd:ee:ff")
        }
    }

    @Test
    fun rejectsSingleDigitOctet() {
        // Octets must be two hex digits (00–ff); bare single digits are ambiguous.
        assertFailsWith<IllegalArgumentException> {
            WakeOnLan.buildMagicPacket("a:bb:cc:dd:ee:ff")
        }
    }

    @Test
    fun rejectsWrongOctetCount() {
        assertFailsWith<IllegalArgumentException> {
            WakeOnLan.buildMagicPacket("aa:bb:cc:dd:ee")
        }
        assertFailsWith<IllegalArgumentException> {
            WakeOnLan.buildMagicPacket("aa:bb:cc:dd:ee:ff:00")
        }
    }
}
