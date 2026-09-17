package com.luminaflex.ui.viewmodel

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SunshineCodecSelectionTest {
    @Test fun prefersAv1ThenHevcThenH264AmongMutualCodecs() {
        val all = setOf("av1", "hevc", "h264")
        assertEquals("av1", sunshinePreferredCodec(0x0001_0101u, all))
        assertEquals("hevc", sunshinePreferredCodec(0x0000_0101u, all))
        assertEquals("h264", sunshinePreferredCodec(0x0000_0001u, all))
    }

    @Test fun rejectsAdvertisedCodecsMissingFromClient() {
        assertEquals("hevc", sunshinePreferredCodec(0x0001_0100u, setOf("hevc", "h264")))
        assertNull(sunshinePreferredCodec(0x0001_0100u, setOf("h264")))
        assertNull(sunshinePreferredCodec(0u, setOf("av1", "hevc", "h264")))
    }
}
