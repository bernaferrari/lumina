package com.lumina.engine.vnc

import kotlin.test.Test
import kotlin.test.assertEquals

class VncTextKeysymTest {
    @Test
    fun textUsesOneKeysymPerCodePoint() {
        val keysyms = buildList { forEachVncTextKeysym("aé界😀\t\n") { add(it) } }
        assertEquals(listOf(0x61, 0xE9, 0x0100754C, 0x0101F600, 0xFF09, 0xFF0D), keysyms)
    }
}
