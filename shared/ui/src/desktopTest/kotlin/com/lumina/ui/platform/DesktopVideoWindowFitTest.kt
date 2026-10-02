package com.lumina.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DesktopVideoWindowFitTest {
    @Test fun adjustsHeightToWholePictureIncludingChrome() {
        assertEquals(1280f to 804f, fittedVideoWindowSize(1280f, 1920, 1080, 1920f, 1080f, 0f, 84f))
        assertEquals(640f to 444f, fittedVideoWindowSize(640f, 1920, 1080, 1920f, 1080f, 0f, 84f))
    }

    @Test fun portraitAndOversizedWindowsStayWithinWorkAreaWithoutCropping() {
        val portrait = assertNotNull(fittedVideoWindowSize(1280f, 1080, 1920, 1920f, 900f, 16f, 84f))
        assertEquals(900f, portrait.second)
        assertEquals(1080f / 1920f, (portrait.first - 16f) / (portrait.second - 84f))
        assertEquals(1280f to 804f, fittedVideoWindowSize(2500f, 1920, 1080, 1280f, 900f, 0f, 84f))
    }

    @Test fun missingPictureOrInvalidWorkAreaDoesNotResizeWindow() {
        assertNull(fittedVideoWindowSize(1280f, 0, 1080, 1920f, 1080f, 0f, 84f))
        assertNull(fittedVideoWindowSize(Float.NaN, 1920, 1080, 1920f, 1080f, 0f, 84f))
        assertNull(fittedVideoWindowSize(1280f, 1920, 1080, 1920f, 80f, 0f, 84f))
    }
}
