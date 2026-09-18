package com.luminaflex.engine.sunshine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SunshinePlaybackDesktopTest {
    @Test
    fun desktopAdvertisesTheBoundedNativePlaybackPath() {
        assertTrue("av1" in sunshineAvailableCodecs())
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
