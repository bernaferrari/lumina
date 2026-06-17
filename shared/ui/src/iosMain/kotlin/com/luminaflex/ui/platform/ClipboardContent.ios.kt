package com.luminaflex.ui.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.UIKit.UIPasteboard
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
actual fun readClipboardContent(): ClipboardContent? {
    val pasteboard = UIPasteboard.generalPasteboard

    val image = pasteboard.image as? UIImage
    if (image != null) {
        val pngData = UIImagePNGRepresentation(image) as? NSData
        val bytes = pngData?.toByteArray()
        if (!bytes.isNullOrEmpty()) {
            return ClipboardContent.Image(
                bytes = bytes,
                fileName = "clipboard.png",
                mimeType = "image/png",
            )
        }
    }

    pasteboard.string?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
        return ClipboardContent.Text(text)
    }

    return null
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val length = this.length.toInt()
    if (length == 0) return ByteArray(0)
    return ByteArray(length).also { bytes ->
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), this@toByteArray.bytes, length.toULong())
        }
    }
}