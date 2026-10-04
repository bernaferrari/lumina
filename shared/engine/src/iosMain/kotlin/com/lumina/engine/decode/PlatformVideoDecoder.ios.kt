package com.lumina.engine.decode

import com.lumina.domain.model.VideoCodec

/** Native decoding and presentation are installed by this viewer's Swift bridge. */
actual fun createPlatformVideoDecoder(
    preferredCodec: VideoCodec,
    nativeSessionGeneration: Long,
    onRecoveryNeeded: () -> Unit,
    onDecodedFrame: (com.lumina.engine.rust.RustVideoFrame) -> Unit,
): PlatformVideoDecoder = IosPassthroughVideoDecoder()
