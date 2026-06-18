package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec

/**
 * iOS decodes in Swift: VideoToolbox for AV1/VP9, libvpx (Rust FFI) for VP8.
 */
actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder =
    IosPassthroughVideoDecoder()