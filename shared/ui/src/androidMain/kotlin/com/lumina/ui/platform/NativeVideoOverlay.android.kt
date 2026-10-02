package com.lumina.ui.platform

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment

@Composable
actual fun NativeVideoOverlay(alignment: Alignment, focusable: Boolean, content: @Composable () -> Unit) {
    Box(contentAlignment = alignment) { content() }
}
