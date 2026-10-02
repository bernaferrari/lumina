package com.lumina.ui.platform

/** Desktop video and controls share the same Compose/Skia surface. */
actual val usesGpuVideoSurface: Boolean = false

actual val supportsTabletViewportGestures: Boolean = false

actual val supportsPinchZoomViewport: Boolean = false
