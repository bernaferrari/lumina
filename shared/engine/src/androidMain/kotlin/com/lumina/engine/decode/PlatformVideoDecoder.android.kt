package com.lumina.engine.decode

import com.lumina.domain.model.VideoCodec

actual fun createPlatformVideoDecoder(
    preferredCodec: VideoCodec,
    nativeSessionGeneration: Long,
    onRecoveryNeeded: () -> Unit,
    onDecodedFrame: (com.lumina.engine.rust.RustVideoFrame) -> Unit,
): PlatformVideoDecoder = AndroidSurfaceVideoDecoder(preferredCodec, nativeSessionGeneration, onDecodedFrame, onRecoveryNeeded)
