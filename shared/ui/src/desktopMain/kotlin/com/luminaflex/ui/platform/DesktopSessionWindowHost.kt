package com.luminaflex.ui.platform

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowState
import com.luminaflex.domain.model.ViewportPreset

class DesktopSessionWindowHost(
    private val windowState: WindowState,
    defaultWidth: Dp = 1280.dp,
    defaultHeight: Dp = 800.dp,
) : SessionWindowHost {

    private val defaultSize = DpSize(defaultWidth, defaultHeight)

    override fun applyPreset(preset: ViewportPreset) {
        if (preset.isFull) {
            windowState.size = defaultSize
            return
        }
        val titleBar = 28.dp
        windowState.size = DpSize(
            width = preset.widthDp.dp,
            height = preset.heightDp.dp + titleBar,
        )
    }

    override fun resetToDefault() {
        windowState.size = defaultSize
    }
}