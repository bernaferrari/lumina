package com.luminaflex.network

import kotlin.test.Test
import kotlin.test.assertEquals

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
}