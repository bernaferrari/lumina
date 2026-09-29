package com.lumina.ui.security

import androidx.compose.runtime.Composable

@Composable
actual fun ObserveSessionStreamBackground(onBackground: () -> Unit, onForeground: () -> Unit) {
    ObserveAppBackground(onBackground, onForeground)
}
