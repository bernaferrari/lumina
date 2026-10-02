package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

@Composable
@OptIn(ExperimentalComposeUiApi::class)
actual fun NativeVideoOverlay(alignment: Alignment, focusable: Boolean, content: @Composable () -> Unit) {
    // A heavyweight macOS JAWT canvas can cover in-window Compose layers,
    // including with interop blending. A platform popup stays above video.
    Popup(
        alignment = alignment,
        properties = PopupProperties(focusable = focusable, consumePointerInputOutside = false),
        content = content,
    )
}
