package com.lumina.ui.render

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
expect fun GpuVideoSurface(
    width: Int,
    height: Int,
    modifier: Modifier = Modifier,
    viewportZoom: Float = 1f,
    viewportPanX: Float = 0f,
    viewportPanY: Float = 0f,
    nativeSessionGeneration: Long = 0L,
    onFramePresented: (Long?) -> Unit = {},
)
