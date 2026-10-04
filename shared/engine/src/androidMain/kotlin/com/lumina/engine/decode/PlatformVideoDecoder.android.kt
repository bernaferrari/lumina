package com.lumina.engine.decode

import com.lumina.domain.model.VideoCodec

actual fun createPlatformVideoDecoder(
    preferredCodec: VideoCodec,
    nativeSessionGeneration: Long,
    onDecodedFrame: (com.lumina.engine.rust.RustVideoFrame) -> Unit,
): PlatformVideoDecoder = AndroidSurfaceVideoDecoder(preferredCodec, nativeSessionGeneration, onDecodedFrame)
