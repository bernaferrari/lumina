package com.luminaflex.ui.render

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.luminaflex.engine.sunshine.SunshineStreamController

@Composable
actual fun SunshineVideoSurface(controller: SunshineStreamController, modifier: Modifier, viewportZoom: Float, viewportPanX: Float, viewportPanY: Float, videoWidth: Int, videoHeight: Int) {
    Box(modifier)
}
