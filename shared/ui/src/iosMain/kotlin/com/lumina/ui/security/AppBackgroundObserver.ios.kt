package com.lumina.ui.security

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification

@Composable
internal actual fun ProtectAppTaskPreview(lockRequired: Boolean) = Unit

@Composable
actual fun ObserveAppBackground(onBackground: () -> Unit, onForeground: () -> Unit) {
    val currentOnBackground = rememberUpdatedState(onBackground)
    val currentOnForeground = rememberUpdatedState(onForeground)
    DisposableEffect(Unit) {
        val center = NSNotificationCenter.defaultCenter
        val observer = center.addObserverForName(
            name = UIApplicationDidEnterBackgroundNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { currentOnBackground.value() }
        val foregroundObserver = center.addObserverForName(
            name = UIApplicationDidBecomeActiveNotification,
            `object` = null,
            queue = NSOperationQueue.mainQueue,
        ) { currentOnForeground.value() }
        onDispose {
            center.removeObserver(observer)
            center.removeObserver(foregroundObserver)
        }
    }
}
