package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay

/** Refresh the accessibility preference while the app is visible, including after Settings returns. */
@Composable
internal actual fun systemReducedMotionRequested(): Boolean {
    val context = LocalContext.current
    val reduced by produceState(initialValue = true, context) {
        while (true) {
            value = android.provider.Settings.Global.getFloat(
                context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) == 0f
            delay(1_000)
        }
    }
    return reduced
}
