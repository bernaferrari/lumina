package com.lumina.ui.platform

import androidx.compose.runtime.Composable

internal actual val supportsAppUpdates: Boolean = false

@Composable
internal actual fun PlatformUpdateSettings() = Unit

actual fun acquireUpdateSession(): UpdateSessionLease? = object : UpdateSessionLease {
    override fun close() = Unit
}
