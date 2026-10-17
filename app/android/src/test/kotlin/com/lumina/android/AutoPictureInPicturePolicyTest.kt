package com.lumina.android

import kotlin.test.Test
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
