package com.luminaflex.ui.platform

import android.graphics.Bitmap
import com.luminaflex.ui.preview.HostPreviewAndroid
import java.io.File

actual fun saveScreenshotPng(
    width: Int,
    height: Int,
    rgba: ByteArray,
    stride: Int,
): String? {
    if (width <= 0 || height <= 0 || stride < width * 4) return null
    val ctx = runCatching { HostPreviewAndroid.context }.getOrNull() ?: return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        val rowOffset = y * stride
        if (rowOffset + width * 4 > rgba.size) {
            bitmap.recycle()
            return null
        }
        var src = rowOffset
        for (x in 0 until width) {
            val r = rgba[src].toInt() and 0xFF
            val g = rgba[src + 1].toInt() and 0xFF
            val b = rgba[src + 2].toInt() and 0xFF
            val a = rgba[src + 3].toInt() and 0xFF
            pixels[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            src += 4
        }
    }
    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
    val dir = File(ctx.filesDir, "screenshots").apply { mkdirs() }
    val file = File(dir, "lumina-screenshot-${System.currentTimeMillis()}.png")
    val ok = file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bitmap.recycle()
    return file.absolutePath.takeIf { ok }
}
