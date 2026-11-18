package com.lumina.ui.platform

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

interface SessionWindowHostPolicy {
    fun updateSessionWindow(connected: Boolean, appLockRequired: Boolean)
}

@Composable
internal actual fun ObserveSessionWindow(connected: Boolean, appLockRequired: Boolean) {
    val host = LocalActivity.current as? SessionWindowHostPolicy ?: return
    DisposableEffect(host, connected, appLockRequired) {
        host.updateSessionWindow(connected, appLockRequired)
        onDispose { host.updateSessionWindow(connected = false, appLockRequired = false) }
    }
}
