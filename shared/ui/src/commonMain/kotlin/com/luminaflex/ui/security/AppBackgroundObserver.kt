package com.luminaflex.ui.security

import androidx.compose.runtime.Composable

/** Observes app/window visibility so live sessions can pause and resume cleanly. */
@Composable
expect fun ObserveAppBackground(onBackground: () -> Unit, onForeground: () -> Unit = {})
