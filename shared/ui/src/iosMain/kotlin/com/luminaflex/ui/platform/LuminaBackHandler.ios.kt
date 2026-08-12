package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
actual fun LuminaBackHandler(enabled: Boolean, onBack: () -> Unit) {
    // iOS back navigation is handled by swipe gestures in the host shell.
}

actual fun Modifier.luminaPlatformBackShortcuts(enabled: Boolean, escapeNavigatesBack: Boolean, onBack: () -> Unit): Modifier = this
