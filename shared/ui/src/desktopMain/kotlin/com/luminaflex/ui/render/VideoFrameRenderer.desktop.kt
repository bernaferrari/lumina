package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.luminaflex.engine.protocol.VideoFrame
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

private var cachedSkiaBitmap: Bitmap? = null
private var cachedWidth: Int = 0
private var cachedHeight: Int = 0

/**
 * Reuses a Skia [Bitmap] backing store and uploads RGBA via [Bitmap.installPixels].
 * Compose Desktop renders through Skia/Metal on macOS — in-place pixel updates avoid
 * per-frame buffer allocation; [Image.makeFromBitmap] re-wraps the same backing store.
 */
actual fun VideoFrame.toImageBitmap(): ImageBitmap? {
    if (width <= 0 || height <= 0 || data.isEmpty()) return null
    val requiredBytes = width * height * 4
    if (data.size < requiredBytes) return null

    val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
    val skiaBitmap = if (cachedWidth == width && cachedHeight == height && cachedSkiaBitmap != null) {
        cachedSkiaBitmap!!
    } else {
        Bitmap().also { bitmap ->
            bitmap.allocPixels(info)
            cachedSkiaBitmap = bitmap
            cachedWidth = width
            cachedHeight = height
        }
    }

    skiaBitmap.installPixels(info, data, stride)
    return Image.makeFromBitmap(skiaBitmap).toComposeImageBitmap()
}