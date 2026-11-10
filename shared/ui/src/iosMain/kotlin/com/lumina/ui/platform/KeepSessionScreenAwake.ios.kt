package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import platform.UIKit.UIApplication

@Composable
internal actual fun KeepSessionScreenAwake(active: Boolean) {
    DisposableEffect(active) {
        val application = UIApplication.sharedApplication
        val previous = application.idleTimerDisabled
        if (active) application.idleTimerDisabled = true
        onDispose { if (active) application.idleTimerDisabled = previous }
    }
}
