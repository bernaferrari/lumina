package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec

/**
 * Desktop decodes via Rust [startFramePump]: macOS uses VideoToolbox HW for AV1/VP9
 * (dav1d/libvpx fallback); Windows/Linux use dav1d + libvpx software decode.
 */
actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder {
    VideoDecoderSurface.attachHandler = { surface, _, _ ->
        val handle = surface as? Long ?: 0L
        if (handle != 0L) {
            DesktopNativePresent.setActive(handle)
        }
    }
    VideoDecoderSurface.detachHandler = {
        DesktopNativePresent.clearActive()
    }
    return DesktopPassthroughVideoDecoder()
}
