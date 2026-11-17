package com.lumina.ui.platform

/** True when the session should render video via a GPU surface (Android TextureView). */
expect val usesGpuVideoSurface: Boolean

/** Empty decoded-picture notices on this platform are emitted after native rendering. */
expect val gpuFrameNoticesArePresented: Boolean

/** Native decoding on this platform cannot produce its first frame until the UI mounts a surface. */
expect val nativeVideoRequiresPresentationSurface: Boolean

/** True on iPad-style clients that benefit from pinch zoom and two-finger scroll. */
expect val supportsTabletViewportGestures: Boolean

/** True on touch clients where two fingers pinch-zoom and pan the remote picture. */
expect val supportsPinchZoomViewport: Boolean

/** True when this runtime can establish which hardware picture was presented. */
expect val canConfirmMonitorPresentation: Boolean
