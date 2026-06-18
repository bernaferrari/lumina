package com.luminaflex.engine.decode

import android.view.Surface
import com.luminaflex.domain.model.VideoCodec
import com.luminaflex.engine.rust.RustVideoFrame

/**
 * Hardware decode directly to a [Surface] (SurfaceView path) — zero-copy, no RGBA fallback.
 */
class AndroidSurfaceVideoDecoder(
    preferredCodec: VideoCodec = VideoCodec.AV1,
) : PlatformVideoDecoder {
    private val mimeType = AndroidMediaCodecSupport.findDecoderMime(preferredCodec)
    private val decoder = LowLatencyMediaCodecDecoder(mimeType, renderToSurface = true)

    fun attachSurface(surface: Surface) {
        decoder.attachOutputSurface(surface)
    }

    fun detachSurface() {
        decoder.detachOutputSurface()
    }

    override fun decode(packet: EncodedVideoPacket): RustVideoFrame? = decoder.decode(packet)

    override fun release() {
        decoder.release()
    }
}