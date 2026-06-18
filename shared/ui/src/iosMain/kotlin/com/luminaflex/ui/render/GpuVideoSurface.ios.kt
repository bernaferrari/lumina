package com.luminaflex.ui.render

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
actual fun GpuVideoSurface(
    width: Int,
    height: Int,
    modifier: Modifier,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
) = Unit