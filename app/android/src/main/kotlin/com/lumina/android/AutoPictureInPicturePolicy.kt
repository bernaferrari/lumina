package com.lumina.android

/**
 * Decides when leaving the app should shrink an active remote session into picture-in-picture.
 *
 * Leaving PiP explicitly (expanding or closing it) must not be undone by the next
 * [onUserLeaveHint], so one leave hint after PiP ends is ignored.
 */
internal class AutoPictureInPicturePolicy {
    var sessionActive: Boolean = false
    private var suppressNextAutoPip = false

    /** Returns true when the activity should enter picture-in-picture now. */
    fun onUserLeaveHint(): Boolean {
        if (suppressNextAutoPip) {
            suppressNextAutoPip = false
            return false
        }
        return sessionActive
    }

    fun onPictureInPictureModeChanged(inPictureInPicture: Boolean) {
        if (!inPictureInPicture) {
            suppressNextAutoPip = true
        }
    }
}
