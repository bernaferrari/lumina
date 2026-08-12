package com.luminaflex.ui.security

import androidx.compose.runtime.Composable

/** Revokes an unlocked app session when the platform moves the app to the background. */
@Composable
expect fun ObserveAppBackground(onBackground: () -> Unit)
