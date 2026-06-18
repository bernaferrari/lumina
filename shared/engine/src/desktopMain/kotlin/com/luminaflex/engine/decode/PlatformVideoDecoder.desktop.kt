package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec

/**
 * Desktop decodes AV1/VP8/VP9 in Rust (dav1d + libvpx) via [startFramePump].
 */
actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder =
    DesktopPassthroughVideoDecoder()