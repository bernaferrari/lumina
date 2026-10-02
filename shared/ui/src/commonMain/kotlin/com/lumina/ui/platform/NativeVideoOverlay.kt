package com.lumina.ui.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/** Session controls share the video's Compose coordinates and lifecycle. */
@Composable
fun NativeVideoOverlay(alignment: Alignment, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = alignment) { content() }
}
