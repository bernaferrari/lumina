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
    fun chromaDimensionsStayEvenWithoutUpscaling() {
        assertEquals(640 to 480, hostCaptureSize(641, 481, 1920, 1080))
        assertFailsWith<IllegalArgumentException> { hostCaptureSize(0, 0, 640, 480) }
    }
}
