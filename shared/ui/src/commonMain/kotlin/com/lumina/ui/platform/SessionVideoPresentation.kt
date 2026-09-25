package com.lumina.ui.platform

/** True when the session should render video via a GPU surface (Android TextureView). */
expect val usesGpuVideoSurface: Boolean

/** True on iPad-style clients that benefit from pinch zoom and two-finger scroll. */
expect val supportsTabletViewportGestures: Boolean

/** True on touch clients where two fingers pinch-zoom and pan the remote picture. */
expect val supportsPinchZoomViewport: Boolean
