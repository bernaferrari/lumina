package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec

/**
 * iOS decodes in Swift (VideoToolbox) inside [lumina_ffi.LuminaFfiBridge].
 */
actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder =
    IosPassthroughVideoDecoder()