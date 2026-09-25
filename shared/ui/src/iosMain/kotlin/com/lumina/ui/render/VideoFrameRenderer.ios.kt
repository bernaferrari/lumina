package com.lumina.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.lumina.engine.protocol.VideoFrame
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * iOS renderer. A single Skia [Bitmap] backing store is owned by the instance
 * and reused across frames; pixels are uploaded in place via
 * [Bitmap.installPixels] and re-wrapped with [Image.makeFromBitmap].
 *
 * Scoping the bitmap to the instance (rather than a process-global mutable) keeps
 * concurrent sessions from aliasing the same buffer.
 *
 * Buffer ownership on the iOS software-decode path: the bytes in
 * [VideoFrame.data] live in one of two rotating buffers owned by
 * `RustEngineBridge` (see `ReusableFrameStaging` there), which copied them once
 * out of the Swift decoder's zero-copy staging. A frame's bytes are valid until
 * two frames later; this renderer uploads them synchronously in the draw phase
 * (invoked from the canvas's draw lambda), well inside that window, and the
 * upload copies into this instance-owned bitmap — the frame's borrowed buffer
 * is never retained past [render] returning.
 */
actual class VideoFrameRenderer {
    private var skiaBitmap: Bitmap? = null
    private var cachedWidth: Int = 0
    private var cachedHeight: Int = 0

    actual fun render(frame: VideoFrame): ImageBitmap? {
        val width = frame.width
        val height = frame.height
        if (width <= 0 || height <= 0 || frame.data.isEmpty()) return null
        val requiredBytes = width * height * 4
        if (frame.data.size < requiredBytes) return null

        val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
        val skiaBitmap = if (cachedWidth == width && cachedHeight == height && this.skiaBitmap != null) {
            this.skiaBitmap!!
        } else {
            Bitmap().also { bitmap ->
                bitmap.allocPixels(info)
                this.skiaBitmap = bitmap
                cachedWidth = width
                cachedHeight = height
            }
        }

        skiaBitmap.installPixels(info, frame.data, frame.stride)
        return Image.makeFromBitmap(skiaBitmap).toComposeImageBitmap()
    }
}
