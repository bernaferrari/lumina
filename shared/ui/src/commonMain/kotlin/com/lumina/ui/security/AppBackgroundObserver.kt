package com.lumina.ui.security

import androidx.compose.runtime.Composable

/** Observes app/window visibility so live sessions can pause and resume cleanly. */
@Composable
expect fun ObserveAppBackground(onBackground: () -> Unit, onForeground: () -> Unit = {})

/** Keeps app content out of the platform's task preview while the app lock is armed. */
@Composable
internal expect fun ProtectAppTaskPreview(lockRequired: Boolean)
