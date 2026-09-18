package com.luminaflex.engine.sunshine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SunshinePlaybackDesktopTest {
    @Test
    fun desktopDoesNotAdvertiseAnUnsafeSunshinePlaybackPath() {
        assertTrue(sunshinePlaybackCapabilities().isEmpty())
        assertTrue(sunshineAvailableCodecs().isEmpty())
    }

    @Test
    fun desktopControllerReportsTypedUnsupportedPlaybackFailure() {
        val controller = SunshineStreamController()

        controller.start(
            SunshineStreamRequest(
                host = "sunshine.local",
                identityJson = "paired-identity",
                codec = "h264",
            ),
        )

        assertEquals(SunshineStreamPhase.FAILED, controller.state.value.phase)
        assertEquals(SunshineSessionDiagnosticCode.UNSUPPORTED_CAPABILITY, controller.state.value.diagnostic?.code)
        assertFailsWith<SunshineUnsupportedCapabilityException> {
            controller.sendInput(SunshineInputEvent.MoveRelative(1f, 1f))
        }
        controller.close()
    }
}
