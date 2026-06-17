package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec

actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder =
    AndroidHardwareVideoDecoder(preferredCodec)