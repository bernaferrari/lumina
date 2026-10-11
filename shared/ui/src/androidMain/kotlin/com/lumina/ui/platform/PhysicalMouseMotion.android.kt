package com.lumina.ui.platform

import androidx.compose.ui.input.pointer.PointerEvent

// Android's input dispatcher owns hover entry; the AWT dialog synthesis does not apply.
internal actual fun isPhysicalMouseEnter(event: PointerEvent): Boolean = true
