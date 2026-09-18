package com.luminaflex.ui.platform

import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import com.luminaflex.ui.preview.HostPreviewAndroid
import java.io.File
import java.io.FileOutputStream

actual fun saveScreenshotPng(width: Int, height: Int, rgba: ByteArray, stride: Int): String? {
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
    val name = "lumina-screenshot-${System.currentTimeMillis()}.png"
    val result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Lumina")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            null
        } else {
            runCatching {
                ctx.contentResolver.openOutputStream(uri).use { output ->
                    checkNotNull(output)
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                ctx.contentResolver.update(uri, values, null, null)
                uri.toString()
            }.getOrElse {
                ctx.contentResolver.delete(uri, null, null)
                null
            }
        }
    } else {
        val dir = File(ctx.filesDir, "screenshots").apply { mkdirs() }
        val file = File(dir, name)
        val ok = FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        file.absolutePath.takeIf { ok }
    }
    bitmap.recycle()
    return result
}
