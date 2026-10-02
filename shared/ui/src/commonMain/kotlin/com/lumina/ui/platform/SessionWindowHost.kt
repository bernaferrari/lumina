package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import com.lumina.domain.model.ViewportPreset

interface SessionWindowHost {
    fun applyPreset(preset: ViewportPreset)

    fun resetToDefault()

    /** Fit a floating viewer window to the complete remote picture, without cropping it. */
    fun fitVideo(width: Int, height: Int, headerHeightDp: Float = 56f) = Unit

    fun setFileDropHandler(enabled: Boolean, onFilesDropped: ((List<String>) -> Unit)?) = Unit

    /** Whether the session can take the whole screen (desktop windows). Observable. */
    val supportsFullscreen: Boolean get() = false

    /** Whether the window currently fills the screen. Observable from composition. */
    val isFullscreen: Boolean get() = false

    fun toggleFullscreen() = Unit
}

object NoOpSessionWindowHost : SessionWindowHost {
    override fun applyPreset(preset: ViewportPreset) = Unit

    override fun resetToDefault() = Unit
}

val LocalSessionWindowHost = staticCompositionLocalOf<SessionWindowHost> { NoOpSessionWindowHost }

@Composable
fun rememberSessionWindowHost(): SessionWindowHost = LocalSessionWindowHost.current
