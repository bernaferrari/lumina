package com.luminaflex.engine.sunshine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SunshinePlaybackDesktopTest {
    @Test
    fun desktopAdvertisesTheBoundedNativePlaybackPath() {
        val codecs = sunshineAvailableCodecs()
        assertTrue(codecs.isNotEmpty())
        assertTrue(codecs.all { it in setOf("av1", "h264", "hevc") })
        assertEquals(
            setOf(SunshinePlaybackCapability.VIDEO, SunshinePlaybackCapability.AUDIO),
            sunshinePlaybackCapabilities(),
        )
    }

    @Test
    fun desktopControllerStartsIdleUntilAStreamIsRequested() {
        val controller = SunshineStreamController()
        assertEquals(SunshineStreamPhase.IDLE, controller.state.value.phase)
        controller.close()
    }
}
