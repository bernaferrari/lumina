package com.lumina.ui.platform

actual val usesGpuVideoSurface: Boolean = true

actual val gpuFrameNoticesArePresented: Boolean = false

actual val nativeVideoRequiresPresentationSurface: Boolean = true

actual val supportsTabletViewportGestures: Boolean = true

actual val supportsPinchZoomViewport: Boolean = true


@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
actual val canConfirmMonitorPresentation: Boolean
    get() = lumina_ffi.LuminaGpuVideoView.supportsPresentationProof()
