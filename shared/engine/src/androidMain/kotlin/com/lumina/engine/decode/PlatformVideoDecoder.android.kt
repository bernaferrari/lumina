package com.lumina.engine.decode

import android.view.Surface
import com.lumina.domain.model.VideoCodec

private var activeDecoder: AndroidSurfaceVideoDecoder? = null
private var attachedSurface: Surface? = null
private var attachedWidth = 0
private var attachedHeight = 0

actual fun createPlatformVideoDecoder(preferredCodec: VideoCodec): PlatformVideoDecoder {
    val decoder = AndroidSurfaceVideoDecoder(preferredCodec)
    activeDecoder = decoder
    // A new decoder generation starts with no attachment recorded.
    attachedSurface = null
    attachedWidth = 0
    attachedHeight = 0
    VideoDecoderSurface.attachHandler = { surface, width, height ->
        // Releasing/recreating the codec is expensive and drops in-flight
        // frames, so only re-attach when the surface or its size actually
        // changed — the compose surface re-attaches on every recomposition.
        val androidSurface = surface as Surface
        if (androidSurface !== attachedSurface || width != attachedWidth || height != attachedHeight) {
            attachedSurface = androidSurface
            attachedWidth = width
            attachedHeight = height
            decoder.attachSurface(androidSurface)
        }
    }
    VideoDecoderSurface.detachHandler = {
        attachedSurface = null
        attachedWidth = 0
        attachedHeight = 0
        decoder.detachSurface()
    }
    return decoder
}
