package com.luminaflex.ui.preview

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.ui.preview.HostPreviewAndroid.context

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
    val file = java.io.File(dir, "${hostId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.jpg")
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
    val file = java.io.File(ctx.filesDir, "previews/${hostId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.jpg")
    return file.absolutePath.takeIf { file.exists() }
}
