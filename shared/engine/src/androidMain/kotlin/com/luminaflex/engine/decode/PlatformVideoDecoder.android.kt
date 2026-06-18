package com.luminaflex.engine.decode

import android.graphics.SurfaceTexture
import com.luminaflex.domain.model.VideoCodec

private var activeDecoder: AndroidSurfaceVideoDecoder? = null

actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder {
    val decoder = AndroidSurfaceVideoDecoder(preferredCodec)
    activeDecoder = decoder
    VideoDecoderSurface.attachHandler = { surfaceTexture, width, height ->
        decoder.attachSurface(surfaceTexture as SurfaceTexture, width, height)
    }
    VideoDecoderSurface.detachHandler = {
        decoder.detachSurface()
    }
    return decoder
}