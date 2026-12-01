package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

@Composable
internal expect fun ObserveSessionWindow(connected: Boolean, appLockRequired: Boolean, pictureSize: androidx.compose.ui.unit.IntSize?)

/**
 * Whether the app is showing as a picture-in-picture window right now. The session shows
 * only the desktop then: a bar or buttons can't be used in a window that small.
 */
object PictureInPicture {
    var active by androidx.compose.runtime.mutableStateOf(false)
}
