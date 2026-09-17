package com.luminaflex.ui.render

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.luminaflex.engine.sunshine.SunshineStreamController

/** Presentation owned by one Sunshine stream, independent of Lumina's session surface. */
@Composable
expect fun SunshineVideoSurface(
    controller: SunshineStreamController,
    modifier: Modifier = Modifier,
    viewportZoom: Float = 1f,
    viewportPanX: Float = 0f,
    viewportPanY: Float = 0f,
    videoWidth: Int = 1280,
    videoHeight: Int = 720,
)
