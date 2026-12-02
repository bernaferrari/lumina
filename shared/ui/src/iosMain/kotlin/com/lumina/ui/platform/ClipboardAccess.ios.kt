@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.ui.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.create
import platform.UIKit.UIImage
import platform.UIKit.UIPasteboard

@OptIn(ExperimentalForeignApi::class)
actual fun readClipboardText(): String? = UIPasteboard.generalPasteboard.string

actual fun writeClipboardText(text: String, sensitive: Boolean) {
    UIPasteboard.generalPasteboard.string = text
}

@OptIn(ExperimentalForeignApi::class)
actual fun writeClipboardContent(content: ClipboardContent) {
    when (content) {
        is ClipboardContent.Text -> writeClipboardText(content.value)
        is ClipboardContent.Image -> {
            val pasteboard = UIPasteboard.generalPasteboard
            content.bytes.usePinned { pinned ->
                val data = NSData.create(bytes = pinned.addressOf(0), length = content.bytes.size.toULong())
                val image = UIImage.imageWithData(data)
                if (image != null) {
                    pasteboard.image = image
                }
            }
        }
    }
}

internal actual val systemConfirmsCopies: Boolean = false
