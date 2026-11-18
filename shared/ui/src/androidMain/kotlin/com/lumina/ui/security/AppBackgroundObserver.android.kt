package com.lumina.ui.security

import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
internal actual fun ProtectAppTaskPreview(lockRequired: Boolean) {
    val window = LocalActivity.current?.window ?: return
    if (!lockRequired) return
    DisposableEffect(window) {
        // Overview can mirror the live window before the activity stops.
        val alreadySecure = window.attributes.flags and FLAG_SECURE != 0
        if (!alreadySecure) window.addFlags(FLAG_SECURE)
        onDispose { if (!alreadySecure) window.clearFlags(FLAG_SECURE) }
    }
}

@Composable
actual fun ObserveAppBackground(onBackground: () -> Unit, onForeground: () -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentOnBackground = rememberUpdatedState(onBackground)
    val currentOnForeground = rememberUpdatedState(onForeground)
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) currentOnBackground.value()
            if (event == Lifecycle.Event.ON_START) currentOnForeground.value()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}
