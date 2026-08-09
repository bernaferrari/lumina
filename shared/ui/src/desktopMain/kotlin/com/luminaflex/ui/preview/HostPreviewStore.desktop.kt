package com.luminaflex.ui.preview

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.luminaflex.engine.protocol.VideoFrame
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.io.File

private fun previewFile(hostId: String): File {
    val dir = File(System.getProperty("user.home"), ".luminaflex/previews")
    dir.mkdirs()
    return File(dir, "${hostId.replace(Regex("[^a-zA-Z0-9._-]"), "_")}.jpg")
}

internal actual suspend fun encodePreviewToFile(hostId: String, frame: VideoFrame): String? {
    val required = frame.width * frame.height * 4
    if (frame.data.size < required) return null
    val info = ImageInfo(frame.width, frame.height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
    val image = Image.makeRaster(info, frame.data, frame.stride)
    val encoded = image.encodeToData(EncodedImageFormat.JPEG, 82) ?: return null
    val file = previewFile(hostId)
    file.writeBytes(encoded.bytes)
    return file.absolutePath
}

internal actual suspend fun decodePreviewFromFile(path: String): ImageBitmap? {
    val file = File(path)
    if (!file.exists()) return null
    return Image.makeFromEncoded(file.readBytes()).toComposeImageBitmap()
}

internal actual suspend fun readStoredPath(hostId: String): String? {
    val file = previewFile(hostId)
    return file.absolutePath.takeIf { file.exists() }
}
