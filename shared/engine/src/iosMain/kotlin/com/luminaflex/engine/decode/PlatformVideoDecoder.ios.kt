@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec
import lumina_ffi.LuminaFfiBridge
import lumina_ffi.LuminaGpuVideoView

/**
 * iOS decodes in Swift: VideoToolbox for AV1/VP9, libvpx (Rust FFI) for VP8.
 */
actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder {
    val bridge = LuminaFfiBridge.shared()
    VideoDecoderSurface.attachHandler = { surface, _, _ ->
        (surface as? LuminaGpuVideoView)?.let { bridge.attachGpuPresentView(it) }
    }
    VideoDecoderSurface.detachHandler = {
        bridge.detachGpuPresentView()
    }
    return IosPassthroughVideoDecoder()
}
