package com.luminaflex.engine.decode

import android.view.Surface
import com.luminaflex.domain.model.VideoCodec

private var activeDecoder: AndroidSurfaceVideoDecoder? = null

actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder {
    val decoder = AndroidSurfaceVideoDecoder(preferredCodec)
    activeDecoder = decoder
    VideoDecoderSurface.attachHandler = { surface, _, _ ->
        decoder.attachSurface(surface as Surface)
    }
    VideoDecoderSurface.detachHandler = {
        decoder.detachSurface()
    }
    return decoder
}
