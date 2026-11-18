package com.lumina.engine.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HostCaptureSizeTest {
    @Test
    fun acceptedBoundsKeepTheWholeLandscapePicture() {
        assertEquals(640 to 360, hostCaptureSize(1920, 1080, 640, 480))
    }

    @Test
    fun portraitPictureFitsWithoutCroppingOrStretching() {
        assertEquals(606 to 1080, hostCaptureSize(1080, 1920, 1920, 1080))
    }

    @Test
    fun rotationFitsBothOrientationsAgainstTheSameConfiguredLimits() {
        assertEquals(486 to 1080, hostCaptureSize(1080, 2400, 1920, 1080))
        assertEquals(1920 to 864, hostCaptureSize(2400, 1080, 1920, 1080))
    }

    @Test
    fun chromaDimensionsStayEvenWithoutUpscaling() {
        assertEquals(640 to 480, hostCaptureSize(641, 481, 1920, 1080))
        assertFailsWith<IllegalArgumentException> { hostCaptureSize(0, 0, 640, 480) }
    }

    @Test
    fun screenCoordinatesAndPressesUseTheConfirmedGeometry() {
        val landscape = HostCaptureInputGeometry(640, 360, 2560, 1440, 200L)
        val portrait = HostCaptureInputGeometry(360, 640, 1440, 2560, 300L)
        assertEquals(true, landscape.accepts(250L))
        assertEquals(false, portrait.accepts(250L))
        assertEquals(false, portrait.accepts(null))
        assertEquals(true, portrait.accepts(300L))
        assertEquals(1439 to 2559, portrait.pointer(359, 639))
        assertEquals(0 to 2559, portrait.touch(-0.5f, 1.5f))
    }
}
