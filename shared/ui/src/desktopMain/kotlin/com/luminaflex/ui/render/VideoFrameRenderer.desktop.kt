package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.luminaflex.engine.protocol.VideoFrame
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

/**
 * Desktop (JVM/Skia) renderer. A single Skia [Bitmap] backing store is owned by
 * the instance and reused across frames of the same dimensions; pixels are
 * uploaded in place via [Bitmap.installPixels] and re-wrapped with
 * [Image.makeFromBitmap]. Compose Desktop rasterizes through Skia/Metal, so the
 * image is uploaded to the GPU before the next frame reuses the bitmap.
 *
 * Scoping the bitmap to the instance (rather than a process-global mutable) keeps
 * concurrent sessions and multi-window viewers from aliasing the same buffer.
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

    /** Test hook: the instance-owned Skia backing store (distinct per renderer). */
    internal val backingBitmapForTest: Bitmap? get() = skiaBitmap
    /** Test hook: width last allocated into the backing store. */
    internal val backingWidthForTest: Int get() = cachedWidth
    /** Test hook: height last allocated into the backing store. */
    internal val backingHeightForTest: Int get() = cachedHeight
}
