package com.luminaflex.engine.decode

/**
 * Bridges UI-owned presentation surfaces to the platform video decoder.
 * Android attaches a [android.graphics.SurfaceTexture] for zero-copy MediaCodec output.
 */
object VideoDecoderSurface {
    var attachHandler: ((surfaceTexture: Any, width: Int, height: Int) -> Unit)? = null
    var detachHandler: (() -> Unit)? = null

    fun attach(surfaceTexture: Any, width: Int, height: Int) {
        attachHandler?.invoke(surfaceTexture, width.coerceAtLeast(1), height.coerceAtLeast(1))
    }

    fun detach() {
        detachHandler?.invoke()
    }
}