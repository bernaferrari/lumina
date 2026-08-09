package com.luminaflex.ui.platform

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

@Composable
actual fun rememberLuminaHaptics(): LuminaHapticFeedback {
    val view: View = LocalView.current
    return remember(view) { AndroidLuminaHaptics(view) }
}

private class AndroidLuminaHaptics(private val view: View) : LuminaHapticFeedback {
    override fun perform(type: LuminaHapticType) {
        view.performHapticFeedback(constantFor(type))
    }

    private fun constantFor(type: LuminaHapticType): Int = when (type) {
        LuminaHapticType.Tap -> HapticFeedbackConstants.VIRTUAL_KEY
        LuminaHapticType.LongPress -> HapticFeedbackConstants.LONG_PRESS
        // GESTURE_END / CONFIRM land on Android 11+; fall back to the pre-R
        // constants so older devices still emit a sensible tick.
        LuminaHapticType.EdgePan ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.GESTURE_END
            } else {
                HapticFeedbackConstants.CONTEXT_CLICK
            }
        LuminaHapticType.ZoomSnap ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.KEYBOARD_TAP
            }
    }
}
