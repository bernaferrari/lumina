package com.lumina.ui.platform

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

actual fun copyScreenshotPng(width: Int, height: Int, rgba: ByteArray, stride: Int): Boolean {
    val context = clipboardContext ?: return false
    val manager = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager ?: return false
    if (width <= 0 || height <= 0 || stride < width * 4) return false
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        val row = y * stride
        if (row + width * 4 > rgba.size) {
            bitmap.recycle()
            return false
        }
        for (x in 0 until width) {
            val offset = row + x * 4
            val r = rgba[offset].toInt() and 0xFF
            val g = rgba[offset + 1].toInt() and 0xFF
            val b = rgba[offset + 2].toInt() and 0xFF
            val a = rgba[offset + 3].toInt() and 0xFF
            pixels[y * width + x] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
    val bytes = ByteArrayOutputStream().use { output ->
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
            bitmap.recycle()
            return false
        }
        output.toByteArray()
    }
    bitmap.recycle()
    val file = java.io.File(context.cacheDir, "lumina-screenshot-${System.nanoTime()}.png")
    file.writeBytes(bytes)
    deleteSupersededClipboardCacheFiles(file, "lumina-screenshot-")
    val uri = androidx.core.content.FileProvider.getUriForFile(context, "com.lumina.app.FileKitFileProvider", file)
    manager.setPrimaryClip(android.content.ClipData.newUri(context.contentResolver, "Screenshot", uri))
    return manager.primaryClip?.getItemAt(0)?.uri == uri
}
