package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.luminaflex.engine.protocol.VideoFrame
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

private var cachedBitmap: ImageBitmap? = null
private var cachedWidth: Int = 0
private var cachedHeight: Int = 0

actual fun VideoFrame.toImageBitmap(): ImageBitmap? {
    if (width <= 0 || height <= 0 || data.isEmpty()) return null
    val requiredBytes = width * height * 4
    if (data.size < requiredBytes) return null

    val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
    val image = Image.makeRaster(info, data, stride)
    val bitmap = image.toComposeImageBitmap()
    if (cachedWidth == width && cachedHeight == height && cachedBitmap != null) {
        cachedBitmap = bitmap
        return bitmap
    }
    cachedWidth = width
    cachedHeight = height
    cachedBitmap = bitmap
    return bitmap
}