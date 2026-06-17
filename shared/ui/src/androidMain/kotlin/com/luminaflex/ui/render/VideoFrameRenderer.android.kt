package com.luminaflex.ui.render

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.luminaflex.engine.protocol.VideoFrame

actual fun VideoFrame.toImageBitmap(): ImageBitmap? {
    if (width <= 0 || height <= 0 || data.isEmpty()) return null
    val pixelCount = width * height
    val requiredBytes = pixelCount * 4
    if (data.size < requiredBytes) return null

    val pixels = IntArray(pixelCount)
    var offset = 0
    for (index in 0 until pixelCount) {
        val r = data[offset].toInt() and 0xFF
        val g = data[offset + 1].toInt() and 0xFF
        val b = data[offset + 2].toInt() and 0xFF
        pixels[index] = -0x1000000 or (r shl 16) or (g shl 8) or b
        offset += 4
    }

    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
    return bitmap.asImageBitmap()
}