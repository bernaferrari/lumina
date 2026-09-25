package com.lumina.ui.preview

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.preview.HostPreviewAndroid.context

internal object HostPreviewAndroid {
    lateinit var context: android.content.Context
}

internal actual suspend fun encodePreviewToFile(hostId: String, frame: VideoFrame): String? {
    val ctx = runCatching { context }.getOrNull() ?: return null
    val required = frame.width * frame.height * 4
    if (frame.data.size < required) return null
    val bitmap = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
    bitmap.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(frame.data))
    val dir = java.io.File(ctx.filesDir, "previews").apply { mkdirs() }
    val file = java.io.File(dir, previewFileName(hostId))
    file.outputStream().use { out ->
        bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)
    }
    bitmap.recycle()
    return file.absolutePath
}

internal actual suspend fun decodePreviewFromFile(path: String): ImageBitmap? {
    val file = java.io.File(path)
    if (!file.exists()) return null
    return android.graphics.BitmapFactory
        .decodeFile(path)
        ?.asImageBitmap()
}

internal actual suspend fun readStoredPath(hostId: String): String? {
    val ctx = runCatching { context }.getOrNull() ?: return null
    val file = java.io.File(ctx.filesDir, "previews/${previewFileName(hostId)}")
    return file.absolutePath.takeIf { file.exists() }
}

/** One directory listing instead of one existence probe per host. */
internal actual suspend fun listStoredPreviews(): Map<String, String> {
    val ctx = runCatching { context }.getOrNull() ?: return emptyMap()
    val files = java.io.File(ctx.filesDir, "previews").listFiles() ?: return emptyMap()
    return files.associate { it.name to it.absolutePath }
}
