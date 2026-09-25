@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.ui.preview

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.lumina.engine.protocol.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSURL
import platform.Foundation.create
import platform.Foundation.dataWithContentsOfURL
import platform.Foundation.writeToFile
import platform.posix.memcpy

private fun previewPath(hostId: String): String {
    val dir = NSHomeDirectory() + "/Documents/lumina/previews"
    NSFileManager.defaultManager.createDirectoryAtPath(
        path = dir,
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    return "$dir/${previewFileName(hostId)}"
}

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun encodePreviewToFile(hostId: String, frame: VideoFrame): String? {
    val required = frame.width * frame.height * 4
    if (frame.data.size < required) return null
    val info = ImageInfo(frame.width, frame.height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
    val image = Image.makeRaster(info, frame.data, frame.stride)
    val encoded = image.encodeToData(EncodedImageFormat.JPEG, 82) ?: return null
    val path = previewPath(hostId)
    val data = encoded.bytes.usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = encoded.bytes.size.toULong())
    }
    if (!data.writeToFile(path, atomically = true)) return null
    return path
}

@OptIn(ExperimentalForeignApi::class)
internal actual suspend fun decodePreviewFromFile(path: String): ImageBitmap? {
    val url = NSURL.fileURLWithPath(path)
    val data = NSData.dataWithContentsOfURL(url) ?: return null
    val bytes = data.toByteArray()
    return Image.makeFromEncoded(bytes).toComposeImageBitmap()
}

internal actual suspend fun readStoredPath(hostId: String): String? {
    val path = previewPath(hostId)
    return path.takeIf { NSFileManager.defaultManager.fileExistsAtPath(path) }
}

/** One directory listing instead of one existence probe per host. */
internal actual suspend fun listStoredPreviews(): Map<String, String> {
    val dir = NSHomeDirectory() + "/Documents/lumina/previews"
    val names = NSFileManager.defaultManager.contentsOfDirectoryAtPath(dir, error = null)
        ?.filterIsInstance<String>()
        ?: return emptyMap()
    return names.associateWith { name -> "$dir/$name" }
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val length = length.toInt()
    if (length == 0) return ByteArray(0)
    return ByteArray(length).also { bytes ->
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), this.bytes, length.toULong())
        }
    }
}
