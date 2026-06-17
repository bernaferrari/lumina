package com.luminaflex.ui.render

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.luminaflex.engine.protocol.VideoFrame
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo

actual fun VideoFrame.toImageBitmap(): ImageBitmap? {
    if (width <= 0 || height <= 0 || data.isEmpty()) return null
    val requiredBytes = width * height * 4
    if (data.size < requiredBytes) return null

    val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
    val image = Image.makeRaster(info, data, stride)
    return image.toComposeImageBitmap()
}