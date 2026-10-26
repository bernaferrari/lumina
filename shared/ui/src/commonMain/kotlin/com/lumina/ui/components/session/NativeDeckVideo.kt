package com.lumina.ui.components.session

import androidx.compose.runtime.Composable
import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_reconnecting
import com.lumina.ui.res.sui_connecting_to_your_computer
import com.lumina.ui.res.sui_native_video_connecting
import com.lumina.ui.res.sui_native_video_turned_off
import com.lumina.ui.res.sui_native_video_updating
import com.lumina.ui.res.sui_substate_connection_interrupted
import com.lumina.ui.res.sui_substate_video_interrupted
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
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
    /** Preserve the connection phase instead of describing every dropped session as an initial connect. */
    val connectionStatus: ConnectionStatus = if (connected) ConnectionStatus.CONNECTED else ConnectionStatus.DISCONNECTED,
) {
    val status: UiText? get() = status(videoStalled = false)

    fun status(videoStalled: Boolean): UiText? = when {
        error != null -> verbatim(error)
        connectionStatus == ConnectionStatus.RECONNECTING -> uiText(Res.string.session_reconnecting)
        connectionStatus == ConnectionStatus.CONNECTING || connectionStatus == ConnectionStatus.NEGOTIATING ->
            uiText(Res.string.sui_connecting_to_your_computer)
        !connected -> uiText(Res.string.sui_substate_connection_interrupted)
        changing -> uiText(Res.string.sui_native_video_updating)
        !enabled -> uiText(Res.string.sui_native_video_turned_off)
        videoStalled -> uiText(Res.string.sui_substate_video_interrupted)
        !live -> uiText(Res.string.sui_native_video_connecting)
        else -> null
    }
}
