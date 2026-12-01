package com.lumina.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AutoPictureInPicturePolicyTest {
    @Test
    fun leavingWithoutASessionStaysFullScreen() {
        val policy = AutoPictureInPicturePolicy()
        assertFalse(policy.onUserLeaveHint())
    }

    @Test
    fun leavingDuringASessionEntersPictureInPicture() {
        val policy = AutoPictureInPicturePolicy()
        policy.sessionActive = true
        assertTrue(policy.onUserLeaveHint())
        assertTrue(policy.onUserLeaveHint())
    }

    @Test
    fun explicitlyLeavingPictureInPictureIsNotUndoneByTheNextLeaveHint() {
        val policy = AutoPictureInPicturePolicy()
        policy.sessionActive = true
        assertTrue(policy.onUserLeaveHint())
        policy.onPictureInPictureModeChanged(inPictureInPicture = true)
        policy.onPictureInPictureModeChanged(inPictureInPicture = false)

        assertFalse(policy.onUserLeaveHint(), "the leave hint right after exiting PiP is the user's choice")
        assertTrue(policy.onUserLeaveHint(), "suppression lasts for exactly one leave hint")
    }

    @Test
    fun endedSessionNeverEntersPictureInPicture() {
        val policy = AutoPictureInPicturePolicy()
        policy.sessionActive = true
        policy.sessionActive = false
        assertFalse(policy.onUserLeaveHint())
    }
}

class PictureInPictureAdmissionTest {
    @Test
    fun connectedPositivePictureIsAdmitted() {
        assertTrue(pictureInPictureEligible(true, false, androidx.compose.ui.unit.IntSize(1280, 720)))
    }

    @Test
    fun lockedDisconnectedAndUndecodedPicturesAreDenied() {
        assertFalse(pictureInPictureEligible(true, true, androidx.compose.ui.unit.IntSize(1280, 720)))
        assertFalse(pictureInPictureEligible(false, false, androidx.compose.ui.unit.IntSize(1280, 720)))
        assertFalse(pictureInPictureEligible(true, false, null))
        assertFalse(pictureInPictureEligible(true, false, androidx.compose.ui.unit.IntSize(0, 720)))
    }


    @Test
    fun deniedAdmissionRestoresThePlatformPictureState() {
        assertFalse(pictureInPictureActiveAfterAdmission(entered = false, platformActive = false))
        assertTrue(pictureInPictureActiveAfterAdmission(entered = false, platformActive = true))
        assertTrue(pictureInPictureActiveAfterAdmission(entered = true, platformActive = false))
    }

    @Test
    fun ordinaryLandscapePortraitAndFourThreeUseTheirActualRatio() {
        assertEquals(PictureInPictureAspect(16, 9), clampedPictureInPictureAspect(16, 9))
        assertEquals(PictureInPictureAspect(9, 16), clampedPictureInPictureAspect(9, 16))
        assertEquals(PictureInPictureAspect(4, 3), clampedPictureInPictureAspect(4, 3))
    }

    @Test
    fun extremeRatiosClampToAndroidBoundsWithoutFloatingPointRounding() {
        assertEquals(PictureInPictureAspect(239, 100), clampedPictureInPictureAspect(240, 100))
        assertEquals(PictureInPictureAspect(100, 239), clampedPictureInPictureAspect(100, 240))
        assertEquals(PictureInPictureAspect(239, 100), clampedPictureInPictureAspect(239, 100))
        assertEquals(PictureInPictureAspect(100, 239), clampedPictureInPictureAspect(100, 239))
    }
}
