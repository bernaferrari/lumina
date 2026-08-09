package com.luminaflex.ui.platform

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri

actual fun readClipboardContent(): ClipboardContent? {
    val context = clipboardContext ?: return null
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = manager?.primaryClip ?: return null
    if (clip.itemCount == 0) return null

    val item = clip.getItemAt(0)
    val uri: Uri? = item.uri
    if (uri != null) {
        readImageFromUri(context, uri)?.let { return it }
    }

    val text = item.coerceToText(context)?.toString()?.trim()
    if (!text.isNullOrBlank()) {
        return ClipboardContent.Text(text)
    }
    return null
}

private fun readImageFromUri(context: Context, uri: Uri): ClipboardContent.Image? {
    val mime = context.contentResolver.getType(uri) ?: return null
    if (!mime.startsWith("image/")) return null

    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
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
