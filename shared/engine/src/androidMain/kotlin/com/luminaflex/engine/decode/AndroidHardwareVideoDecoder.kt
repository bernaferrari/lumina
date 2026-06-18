package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.rust.RustVideoFrame

/**
 * Software-style RGBA readback path — only when no presentation surface is available.
 * Prefer [AndroidSurfaceVideoDecoder] on Android clients.
 */
class AndroidHardwareVideoDecoder(
    preferredCodec: VideoCodec = VideoCodec.AV1,
) : PlatformVideoDecoder {
    private val mimeType = AndroidMediaCodecSupport.findDecoderMime(preferredCodec)
    private val decoder = LowLatencyMediaCodecDecoder(mimeType, renderToSurface = false)

    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? = decoder.decode(packet)

    override fun release() {
        decoder.release()
    }
}

typealias AndroidAv1Decoder = AndroidHardwareVideoDecoder