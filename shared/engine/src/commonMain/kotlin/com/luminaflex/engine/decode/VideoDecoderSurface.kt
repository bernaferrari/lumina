package com.luminaflex.engine.decode

/**
 * Bridges UI-owned presentation surfaces to the platform video decoder.
 * Android attaches a [android.view.Surface] from [android.view.SurfaceView] for zero-copy output.
 */
object VideoDecoderSurface {
    var attachHandler: ((surface: Any, width: Int, height: Int) -> Unit)? = null
    var detachHandler: (() -> Unit)? = null

    fun attach(surface: Any, width: Int, height: Int) {
        attachHandler?.invoke(surface, width.coerceAtLeast(1), height.coerceAtLeast(1))
    }

    fun detach() {
        detachHandler?.invoke()
    }
}
