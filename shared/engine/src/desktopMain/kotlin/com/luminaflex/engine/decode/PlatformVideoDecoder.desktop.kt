package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec

/**
 * Desktop decodes AV1/VP8/VP9 in Rust (dav1d + libvpx) via [startFramePump].
 * macOS VideoToolbox HW decode is a follow-up (encode already uses VT).
 */
actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder =
    DesktopPassthroughVideoDecoder()