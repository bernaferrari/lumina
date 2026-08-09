package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect

private var sessionPictureInPictureHandler: ((Boolean) -> Unit)? = null

fun bindSessionPictureInPictureHandler(handler: (Boolean) -> Unit) {
    sessionPictureInPictureHandler = handler
}

@Composable
actual fun ObserveSessionPictureInPicture(active: Boolean) {
    DisposableEffect(active) {
        sessionPictureInPictureHandler?.invoke(active)
        onDispose { sessionPictureInPictureHandler?.invoke(false) }
    }
}
