package com.luminaflex.ui.render

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.luminaflex.engine.protocol.VideoFrame

/**
 * Android software-fallback renderer (used when the GPU/SurfaceView path is not
 * active; [GpuVideoSurface] remains the default).
 *
 * Reuses a single [IntArray] scratch buffer and a single [Bitmap] across frames,
 * growing/reallocating them only when the frame dimensions change. Previously
 * every frame allocated a fresh [IntArray] of `width * height` ints and a fresh
 * [Bitmap], which caused heavy GC pressure at up to 60fps. [Bitmap.setPixels]
 * performs the native bulk copy of the ARGB ints into the bitmap's pixel store.
 *
 * The RGBA→ARGB packing loop is unavoidable: Android ARGB_8888 stores
 * premultiplied ARGB ints, so raw RGBA bytes cannot be memcpy'd in (the byte
 * order differs and red/blue would swap). Frames from the bridge are opaque
 * (alpha hard-set to 0xFF), so premultiplication is a no-op.
 */
actual class VideoFrameRenderer {
    private var pixelBuffer: IntArray = IntArray(0)
    private var bitmap: Bitmap? = null
    private var cachedWidth: Int = 0
    private var cachedHeight: Int = 0

    actual fun render(frame: VideoFrame): ImageBitmap? {
        val width = frame.width
        val height = frame.height
        if (width <= 0 || height <= 0 || frame.data.isEmpty()) return null
        val pixelCount = width * height
        val requiredBytes = pixelCount * 4
        if (frame.data.size < requiredBytes) return null

        // Reuse a single IntArray scratch buffer; grow it only when the frame grows.
        // (A smaller frame reuses a larger buffer — setPixels reads exactly pixelCount ints.)
        val pixels =
            if (pixelBuffer.size >= pixelCount) {
                pixelBuffer
            } else {
                IntArray(pixelCount).also { pixelBuffer = it }
            }

        // Pack RGBA bytes → opaque ARGB ints into the reused scratch buffer.
        val data = frame.data
        var src = 0
        var dst = 0
        while (dst < pixelCount) {
            pixels[dst] = -0x1000000 or
                ((data[src].toInt() and 0xFF) shl 16) or
                ((data[src + 1].toInt() and 0xFF) shl 8) or
                (data[src + 2].toInt() and 0xFF)
            src += 4
            dst++
        }

        // Reuse a single Bitmap across frames; recreate it only on a dimension change.
        val bitmap =
            if (this.bitmap != null && cachedWidth == width && cachedHeight == height) {
                this.bitmap!!
            } else {
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                    this.bitmap = it
                    cachedWidth = width
                    cachedHeight = height
                }
            }
        // Native bulk copy of the ARGB ints into the (mutable) bitmap's pixel store.
        bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        return bitmap.asImageBitmap()
    }
}
