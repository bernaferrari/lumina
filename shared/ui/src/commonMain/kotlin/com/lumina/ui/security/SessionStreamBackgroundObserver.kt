package com.lumina.ui.security

import androidx.compose.runtime.Composable

/** Pause session video only when the platform actually backgrounds the app. */
@Composable
expect fun ObserveSessionStreamBackground(onBackground: () -> Unit, onForeground: () -> Unit)
