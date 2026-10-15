package com.lumina.ui.platform

import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

actual fun saveScreenshotPng(width: Int, height: Int, rgba: ByteArray, stride: Int): String? {
    val image = desktopScreenshotImage(width, height, rgba, stride) ?: return null
    val dir = File(System.getProperty("user.home"), "Pictures")
        .takeIf { it.parentFile != null && (it.exists() || it.mkdirs()) }
        ?: File(System.getProperty("java.io.tmpdir"))
    val file = File(dir, "lumina-screenshot-${System.currentTimeMillis()}.png")
    return file.absolutePath.takeIf { ImageIO.write(image, "png", file) }
}

/** Validate complete rows before allocation or touching clipboard/files. */
internal fun desktopScreenshotImage(width: Int, height: Int, rgba: ByteArray, stride: Int): BufferedImage? {
    val rowBytes = width.toLong() * 4
    val requiredBytes = (height.toLong() - 1) * stride + rowBytes
    if (width <= 0 || height <= 0 || stride < rowBytes || requiredBytes > rgba.size || requiredBytes < 0) return null
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
    val rowPixels = IntArray(width)
    for (y in 0 until height) {
        val rowOffset = y * stride
        if (rowOffset + width * 4 > rgba.size) return null
        var src = rowOffset
        for (x in 0 until width) {
            val r = rgba[src].toInt() and 0xFF
            val g = rgba[src + 1].toInt() and 0xFF
            val b = rgba[src + 2].toInt() and 0xFF
            val a = rgba[src + 3].toInt() and 0xFF
            rowPixels[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            src += 4
        }
        image.setRGB(0, y, width, 1, rowPixels, 0, width)
    }
    return image
}
