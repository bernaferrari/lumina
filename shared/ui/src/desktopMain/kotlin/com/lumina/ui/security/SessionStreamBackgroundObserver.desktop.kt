package com.lumina.ui.security

import androidx.compose.runtime.Composable

@Composable
actual fun ObserveSessionStreamBackground(onBackground: () -> Unit, onForeground: () -> Unit) {
    // Losing keyboard focus to another desktop app is not a background
    // transition. The viewer stays connected until the session is closed.
}
