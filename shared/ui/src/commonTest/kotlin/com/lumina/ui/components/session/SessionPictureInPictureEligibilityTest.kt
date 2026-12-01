package com.lumina.ui.components.session

import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionPictureInPictureEligibilityTest {
    private fun size(
        overHome: Boolean = false,
        connected: Boolean = true,
        privacyLocked: Boolean = false,
        nativeVideoSession: Boolean = false,
        nativeVideoEnabled: Boolean = true,
        sunshinePicture: Boolean = false,
        sunshineVideoEnabled: Boolean = true,
        sunshineStreaming: Boolean = false,
        decodedPictureSize: IntSize? = IntSize(1280, 720),
        sunshinePictureSize: IntSize? = null,
    ) = sessionPictureInPictureSize(
        overHome = overHome,
        connected = connected,
        privacyLocked = privacyLocked,
        nativeVideoSession = nativeVideoSession,
        nativeVideoEnabled = nativeVideoEnabled,
        sunshinePicture = sunshinePicture,
        sunshineVideoEnabled = sunshineVideoEnabled,
        sunshineStreaming = sunshineStreaming,
        decodedPictureSize = decodedPictureSize,
        sunshinePictureSize = sunshinePictureSize,
    )

    @Test
    fun overHomeDisconnectedLockedOrUndecodedPicturesAreIneligible() {
        assertNull(size(overHome = true))
        assertNull(size(connected = false))
        assertNull(size(privacyLocked = true))
        assertNull(size(decodedPictureSize = null))
        assertNull(size(decodedPictureSize = IntSize(0, 720)))
    }

    @Test
    fun ordinaryBridgeAndNativeVideoUseTheDecodedPicture() {
        assertEquals(IntSize(1280, 720), size())
        assertEquals(IntSize(1024, 768), size(nativeVideoSession = true, decodedPictureSize = IntSize(1024, 768)))
    }

    @Test
    fun disabledNativeOrSunshineVideoIsControlsOnlyAndIneligible() {
        assertNull(size(nativeVideoSession = true, nativeVideoEnabled = false))
        assertNull(
            size(
                sunshinePicture = true,
                sunshineVideoEnabled = false,
                sunshineStreaming = true,
                sunshinePictureSize = IntSize(1280, 720),
            ),
        )
    }

    @Test
    fun sunshineRequiresStreamingPositiveDimensions() {
        assertNull(size(sunshinePicture = true, sunshinePictureSize = IntSize(1280, 720)))
        assertNull(size(sunshinePicture = true, sunshineStreaming = true, sunshinePictureSize = IntSize(0, 720)))
        assertEquals(
            IntSize(1280, 720),
            size(sunshinePicture = true, sunshineStreaming = true, sunshinePictureSize = IntSize(1280, 720)),
        )
    }
}
