package com.luminaflex.ui.platform

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.luminaflex.ui.preview.HostPreviewAndroid
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicLong

private const val SCREENSHOT_PROVIDER_SUFFIX = ".ScreenshotFileProvider"
private const val MAX_SCREENSHOT_PIXELS = 33_177_600L
private const val MAX_SCREENSHOT_BYTES = 128L * 1024L * 1024L
private val screenshotSequence = AtomicLong(0)

actual fun saveScreenshotPng(width: Int, height: Int, rgba: ByteArray, stride: Int): String? {
    if (!isValidScreenshotBuffer(width, height, rgba, stride)) return null
    val context = runCatching { HostPreviewAndroid.context.applicationContext }.getOrNull() ?: return null
    val bitmap = runCatching {
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { result ->
            val rowPixels = IntArray(width)
            for (y in 0 until height) {
                var sourceOffset = y * stride
                for (x in rowPixels.indices) {
                    val red = rgba[sourceOffset].toInt() and 0xFF
                    val green = rgba[sourceOffset + 1].toInt() and 0xFF
                    val blue = rgba[sourceOffset + 2].toInt() and 0xFF
                    val alpha = rgba[sourceOffset + 3].toInt() and 0xFF
                    rowPixels[x] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                    sourceOffset += 4
                }
                result.setPixels(rowPixels, 0, width, 0, y, width, 1)
            }
        }
    }.getOrNull() ?: return null

    return try {
        val name = nextScreenshotName()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToMediaStore(context, bitmap, name)
        } else {
            saveToPrivateFilesAndShare(context, bitmap, name)
        }
    } finally {
        bitmap.recycle()
    }
}

/** Kept small and pure so malformed or unbounded frames fail before Bitmap allocation. */
internal fun isValidScreenshotBuffer(width: Int, height: Int, rgba: ByteArray, stride: Int): Boolean {
    if (width <= 0 || height <= 0 || stride <= 0) return false
    val rowBytes = width.toLong() * 4L
    val pixelCount = width.toLong() * height.toLong()
    val requiredBytes = stride.toLong() * height.toLong()
    val lastAccessedByte = (height - 1).toLong() * stride.toLong() + rowBytes
    return rowBytes <= stride.toLong() &&
        pixelCount <= MAX_SCREENSHOT_PIXELS &&
        requiredBytes in 1..MAX_SCREENSHOT_BYTES &&
        lastAccessedByte <= rgba.size.toLong()
}

private fun nextScreenshotName(): String = "lumina-screenshot-${System.currentTimeMillis()}-${screenshotSequence.incrementAndGet()}.png"

private fun saveToMediaStore(context: Context, bitmap: Bitmap, name: String): String? {
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Lumina")
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        ?: return null
    return runCatching {
        context.contentResolver.openOutputStream(uri).use { output ->
            checkNotNull(output)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
        values.clear()
        values.put(MediaStore.Images.Media.IS_PENDING, 0)
        context.contentResolver.update(uri, values, null, null)
        uri.toString()
    }.getOrElse {
        context.contentResolver.delete(uri, null, null)
        null
    }
}

private fun saveToPrivateFilesAndShare(context: Context, bitmap: Bitmap, name: String): String? {
    val directory = File(context.filesDir, "screenshots")
    if ((!directory.exists() && !directory.mkdirs()) || !directory.isDirectory) return null
    val file = File(directory, name)
    val saved = runCatching {
        FileOutputStream(file).use { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
        }
    }.getOrElse {
        file.delete()
        return null
    }
    if (!saved || !file.isFile || file.length() <= 0L) {
        file.delete()
        return null
    }

    // Android 26–28 have no scoped MediaStore write path. Expose the durable
    // file through a read-only FileProvider and open the system share sheet.
    // The application context is intentional: a screenshot may be requested
    // while no Activity instance is currently available. If the chooser cannot
    // be opened, remove the private-only artifact instead of reporting a save
    // that the user cannot reach.
    if (!shareScreenshot(context, file)) {
        file.delete()
        return null
    }
    return file.absolutePath
}

private fun shareScreenshot(context: Context, file: File): Boolean {
    val uri = try {
        FileProvider.getUriForFile(
            context,
            context.packageName + SCREENSHOT_PROVIDER_SUFFIX,
            file,
        )
    } catch (error: java.util.concurrent.CancellationException) {
        throw error
    } catch (_: Throwable) {
        return false
    }

    val share = Intent(Intent.ACTION_SEND).apply {
        type = "image/png"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("Lumina screenshot", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return try {
        context.startActivity(
            Intent.createChooser(share, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        true
    } catch (error: java.util.concurrent.CancellationException) {
        throw error
    } catch (_: Throwable) {
        false
    }
}
