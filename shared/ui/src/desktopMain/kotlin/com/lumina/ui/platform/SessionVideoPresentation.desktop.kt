package com.lumina.ui.platform

import com.lumina.engine.decode.DesktopNativePresent

/** macOS hosts a native AVSampleBufferDisplayLayer. Linux/Windows stay on Skia. */
actual val usesGpuVideoSurface: Boolean = DesktopNativePresent.available

actual val supportsTabletViewportGestures: Boolean = false

actual val supportsPinchZoomViewport: Boolean = false
