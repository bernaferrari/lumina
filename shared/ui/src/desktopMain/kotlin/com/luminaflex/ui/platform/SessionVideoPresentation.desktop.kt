package com.luminaflex.ui.platform

import com.luminaflex.engine.decode.DesktopNativePresent

/** macOS hosts a native AVSampleBufferDisplayLayer. Linux/Windows stay on Skia. */
actual val usesGpuVideoSurface: Boolean = DesktopNativePresent.available

actual val supportsTabletViewportGestures: Boolean = false
