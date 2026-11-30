@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.decode

import com.lumina.domain.model.VideoCodec

actual fun createPlatformVideoDecoder(
    preferredCodec: VideoCodec,
    nativeSessionGeneration: Long,
    onRecoveryNeeded: () -> Unit,
    onDecodedFrame: (com.lumina.engine.rust.RustVideoFrame) -> Unit,
): PlatformVideoDecoder {
    require(preferredCodec == VideoCodec.H264) { "iOS Gliff decoding requires H.264" }
    return IosGliffVideoDecoder(nativeSessionGeneration, onRecoveryNeeded, onDecodedFrame)
}
