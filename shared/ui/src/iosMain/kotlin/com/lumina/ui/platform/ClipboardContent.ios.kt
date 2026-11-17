package com.lumina.ui.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIPasteboard
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
actual fun readClipboardContent(): ClipboardContent? {
    val pasteboard = UIPasteboard.generalPasteboard

    val image = pasteboard.image
    if (image != null) {
        val bytes = UIImagePNGRepresentation(image)?.toByteArray()
        if (bytes != null && bytes.isNotEmpty()) {
            return ClipboardContent.Image(
                bytes = bytes,
                fileName = "clipboard.png",
                mimeType = "image/png",
            )
        }
    }

    pasteboard.string?.takeIf { it.isNotEmpty() }?.let { text ->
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

internal actual suspend fun readClipboardContentForTransfer(): ClipboardContent? = readClipboardContent()
