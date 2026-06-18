package com.luminaflex.ui.render

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
expect fun GpuVideoSurface(
    width: Int,
    height: Int,
    modifier: Modifier = Modifier,
)