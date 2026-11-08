package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled

/** Follow live changes to iOS Reduce Motion; the app root shares this value with its controls. */
@Composable
internal actual fun systemReducedMotionRequested(): Boolean {
    val reduced by produceState(initialValue = UIAccessibilityIsReduceMotionEnabled()) {
        while (true) {
            value = UIAccessibilityIsReduceMotionEnabled()
            delay(1_000)
        }
    }
    return reduced
}
