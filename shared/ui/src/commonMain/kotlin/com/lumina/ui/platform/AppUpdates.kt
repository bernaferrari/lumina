package com.lumina.ui.platform

import androidx.compose.runtime.Composable

/** Mobile releases use their app store. Desktop exposes the installed updater. */
internal expect val supportsAppUpdates: Boolean

@Composable
internal expect fun PlatformUpdateSettings()

interface UpdateSessionLease {
    fun close()
}

/** Null means an update has reserved the desktop; no connection may be started. */
expect fun acquireUpdateSession(): UpdateSessionLease?
