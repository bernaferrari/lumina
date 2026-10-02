package com.lumina.ui.components.session

import androidx.compose.runtime.Composable

/** Native presentation owns its pointer and hardware input; the deck owns shared chrome. */
internal class NativeDeckVideo(
    val enabled: Boolean,
    val changing: Boolean,
    val live: Boolean,
    val connected: Boolean,
    val error: String?,
    val width: Int,
    val height: Int,
    val touchMode: Boolean,
    val audioSupported: Boolean,
    val audioEnabled: Boolean,
    val onEnabledChange: (Boolean) -> Unit,
    val onTouchModeChange: (Boolean) -> Unit,
    val onFit: () -> Unit,
    val onToggleAudio: () -> Unit,
    val surface: @Composable () -> Unit,
) {
    val status: String?
        get() = when {
            changing -> "Updating video…"
            error != null -> error
            !connected -> "Connecting to your computer…"
            !enabled -> "Video is turned off"
            !live -> "Connecting video…"
            else -> null
        }
}
