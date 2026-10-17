package com.lumina.ui.components.session

import androidx.compose.runtime.Composable
import com.lumina.ui.viewmodel.session.FittedViewportTransform
import com.lumina.ui.viewmodel.session.SessionViewportTransform
import kotlinx.coroutines.flow.StateFlow

/** The shared video view owns pointer and hardware input; the deck owns controls. */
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
    val surface: @Composable (onPhysicalKeyDown: () -> Unit) -> Unit,
    /**
     * The picture's pinch-zoom camera, so overlays line up with what's on screen. A
     * side-channel rather than values: a pinch must not recompose the whole deck.
     */
    val viewportTransform: StateFlow<SessionViewportTransform> = FittedViewportTransform,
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
