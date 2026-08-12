package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

@Composable
actual fun LuminaBackHandler(enabled: Boolean, onBack: () -> Unit) {
    // Keyboard shortcuts are applied via [Modifier.luminaBackShortcuts] on the screen root.
}

actual fun Modifier.luminaPlatformBackShortcuts(enabled: Boolean, escapeNavigatesBack: Boolean, onBack: () -> Unit): Modifier {
    if (!enabled) return this
    return onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown &&
            ((escapeNavigatesBack && event.key == Key.Escape) || (event.key == Key.W && event.isMetaPressed))
        ) {
            onBack()
            true
        } else {
            false
        }
    }
}
