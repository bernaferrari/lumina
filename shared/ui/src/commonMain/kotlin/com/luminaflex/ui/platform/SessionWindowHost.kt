package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import com.luminaflex.domain.model.ViewportPreset

interface SessionWindowHost {
    fun applyPreset(preset: ViewportPreset)

    fun resetToDefault()

    fun setFileDropHandler(enabled: Boolean, onFilesDropped: ((List<String>) -> Unit)?) = Unit
}

object NoOpSessionWindowHost : SessionWindowHost {
    override fun applyPreset(preset: ViewportPreset) = Unit

    override fun resetToDefault() = Unit
}

val LocalSessionWindowHost = staticCompositionLocalOf<SessionWindowHost> { NoOpSessionWindowHost }

@Composable
fun rememberSessionWindowHost(): SessionWindowHost = LocalSessionWindowHost.current
