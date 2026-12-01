package com.lumina.ui.platform

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect

interface SessionWindowHostPolicy {
    fun updateSessionWindow(connected: Boolean, appLockRequired: Boolean, pictureSize: androidx.compose.ui.unit.IntSize?)
}

@Composable
internal actual fun ObserveSessionWindow(connected: Boolean, appLockRequired: Boolean, pictureSize: androidx.compose.ui.unit.IntSize?) {
    val host = LocalActivity.current as? SessionWindowHostPolicy ?: return
    LaunchedEffect(host, connected, appLockRequired, pictureSize) {
        host.updateSessionWindow(connected, appLockRequired, pictureSize)
    }
    DisposableEffect(host) {
        onDispose { host.updateSessionWindow(connected = false, appLockRequired = false, pictureSize = null) }
    }
}
