@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.luminaflex.ui.platform

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.Foundation.NSData
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.Foundation.create
import platform.Foundation.writeToFile

private const val MAX_SCREENSHOT_PIXELS = 33_177_600L
private const val MAX_SCREENSHOT_BYTES = 128L * 1024L * 1024L

actual fun saveScreenshotPng(width: Int, height: Int, rgba: ByteArray, stride: Int): String? {
    if (width <= 0 || height <= 0 || stride.toLong() < width.toLong() * 4L) return null
    val requiredBytes = stride.toLong() * height
    if (width.toLong() * height.toLong() > MAX_SCREENSHOT_PIXELS ||
        requiredBytes !in 1..MAX_SCREENSHOT_BYTES ||
        requiredBytes != rgba.size.toLong()
    ) {
        return null
    }

    val info = ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL)
    val encoded = Image.makeRaster(info, rgba, stride).encodeToData(EncodedImageFormat.PNG) ?: return null
    val data =
        encoded.bytes.usePinned { pinned ->
            NSData.create(bytes = pinned.addressOf(0), length = encoded.bytes.size.toULong())
        }
    val uniqueId = NSUUID().UUIDString
    val path = "${NSTemporaryDirectory()}lumina-screenshot-$uniqueId.png"
    return path.takeIf { data.writeToFile(it, atomically = true) }
}
