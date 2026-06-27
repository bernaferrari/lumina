@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.luminaflex.ui.platform

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGDataProviderCreateWithData
import platform.CoreGraphics.CGImageCreate
import platform.CoreGraphics.kCGImageAlphaLast
import platform.CoreGraphics.kCGRenderingIntentDefault
import platform.Foundation.NSData
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation

actual fun saveScreenshotPng(
    width: Int,
    height: Int,
    rgba: ByteArray,
    stride: Int,
): String? {
    if (width <= 0 || height <= 0 || stride < width * 4) return null
    val bytesPerRow = width * 4
    val packed = if (stride == bytesPerRow) {
        rgba
    } else {
        ByteArray(bytesPerRow * height).also { out ->
            for (y in 0 until height) {
                if (y * stride + bytesPerRow > rgba.size) return null
                System.arraycopy(rgba, y * stride, out, y * bytesPerRow, bytesPerRow)
            }
        }
    }
    // Copy into NSData so the backing memory stays valid while CoreGraphics reads it.
    val backing = packed.usePinned { pin ->
        NSData.create(bytes = pin.addressOf(0), length = packed.size.toULong())
    } ?: return null
    val provider = CGDataProviderCreateWithData(null, backing.bytes, backing.length.toLong(), null)
        ?: return null
    val cgImage = CGImageCreate(
        width.toULong(),
        height.toULong(),
        bitsPerComponent = 8u,
        bitsPerPixel = 32u,
        bytesPerRow = bytesPerRow.toULong(),
        space = CGColorSpaceCreateDeviceRGB(),
        bitmapInfo = kCGImageAlphaLast.value,
        provider = provider,
        decode = null,
        shouldInterpolate = false,
        intent = kCGRenderingIntentDefault,
    ) ?: return null
    val image = UIImage.imageWithCGImage(cgImage) ?: return null
    val png = UIImagePNGRepresentation(image) ?: return null
    val path = NSTemporaryDirectory() + "lumina-screenshot-${platform.Foundation.NSDate().timeIntervalSince1970().toLong()}.png"
    return if (png.writeToFile(path, atomically = true)) path else null
}
