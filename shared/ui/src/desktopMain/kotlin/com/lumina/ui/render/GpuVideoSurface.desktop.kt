package com.lumina.ui.render

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Desktop frames render in the shared Compose canvas alongside its controls. */
@Suppress("UNUSED_PARAMETER")
@Composable
actual fun GpuVideoSurface(
    width: Int,
    height: Int,
    modifier: Modifier,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
    nativeSessionGeneration: Long,
    onFramePresented: (Long?) -> Unit,
) = Unit
