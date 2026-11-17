package com.lumina.ui.platform

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_CLIPBOARD_IMAGE_BYTES = 8 * 1024 * 1024

actual fun readClipboardContent(): ClipboardContent? = try {
    readAndroidClipboardContent()
} catch (_: ClipboardImageTooLargeException) {
    null
}

private fun readAndroidClipboardContent(): ClipboardContent? {
    val context = clipboardContext ?: return null
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = manager?.primaryClip ?: return null
    if (clip.itemCount == 0) return null

    val item = clip.getItemAt(0)
    val uri: Uri? = item.uri
    if (uri != null && clip.description.hasMimeType("image/*")) {
        return readImageFromUri(context, uri)
    }

    val text = item.coerceToText(context)?.toString()
    if (!text.isNullOrEmpty()) {
        return ClipboardContent.Text(text)
    }
    return null
}

private fun readImageFromUri(context: Context, uri: Uri): ClipboardContent.Image? {
    val mime: String
    val bytes: ByteArray
    try {
        mime = context.contentResolver.getType(uri) ?: return null
        if (!mime.startsWith("image/")) return null
        bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = ByteArray(32 * 1024)
            val output = ByteArrayOutputStream()
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > MAX_CLIPBOARD_IMAGE_BYTES - output.size()) throw ClipboardImageTooLargeException()
                output.write(buffer, 0, count)
            }
            output.toByteArray()
        } ?: return null
    } catch (_: IOException) {
        return null
    } catch (_: SecurityException) {
        return null
    }
    val extension =
        when {
            mime.contains("png") -> "png"
            mime.contains("gif") -> "gif"
            mime.contains("webp") -> "webp"
            else -> "jpg"
        }
    return ClipboardContent.Image(
        bytes = bytes,
        fileName = "clipboard.$extension",
        mimeType = mime,
    )
}


internal actual suspend fun readClipboardContentForTransfer(): ClipboardContent? =
    withContext(Dispatchers.IO) { readAndroidClipboardContent() }
