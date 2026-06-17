package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec

/**
 * Desktop uses dav1d inside Rust ([startFramePump]) today.
 * Encoded-pump + VideoToolbox (macOS) / Media Foundation (Windows) is the next step.
 */
actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder =
    DesktopPassthroughVideoDecoder()