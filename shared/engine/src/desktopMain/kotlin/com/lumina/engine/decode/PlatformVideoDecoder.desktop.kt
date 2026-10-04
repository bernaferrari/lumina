package com.lumina.engine.decode

import com.lumina.domain.model.VideoCodec

/**
 * Desktop decodes via Rust [startFramePump]: macOS uses VideoToolbox HW for AV1/VP9
 * (dav1d/libvpx fallback); Windows/Linux use dav1d + libvpx software decode.
 */
actual fun createPlatformVideoDecoder(
    preferredCodec: VideoCodec,
    nativeSessionGeneration: Long,
    onRecoveryNeeded: () -> Unit,
    onDecodedFrame: (com.lumina.engine.rust.RustVideoFrame) -> Unit,
): PlatformVideoDecoder = DesktopPassthroughVideoDecoder()
