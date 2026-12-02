package com.lumina.ui.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.LongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.CoreFoundation.CFDataCreate
import platform.CoreFoundation.CFDictionaryGetValue
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFNumberGetValue
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.kCFNumberSInt64Type
import platform.Foundation.NSData
import platform.ImageIO.CGImageSourceCopyPropertiesAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.kCGImagePropertyPixelHeight
import platform.ImageIO.kCGImagePropertyPixelWidth
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIPasteboard
import platform.posix.memcpy

private val imageTypes = listOf("public.png", "public.jpeg", "com.compuserve.gif", "public.heic", "public.tiff", "com.microsoft.bmp")

internal actual suspend fun readClipboardContentForTransfer(): ClipboardContent? {
    val (type, data) = withContext(Dispatchers.Main) {
        val pasteboard = UIPasteboard.generalPasteboard
        val type = imageTypes.firstOrNull { it in pasteboard.pasteboardTypes }
        type to type?.let(pasteboard::dataForPasteboardType)
    }
    if (data != null) {
        val image = withContext(Dispatchers.Default) { readBoundedImage(type, data) }
        if (image != null) return image
    }
    return withContext(Dispatchers.Main) { readClipboardText()?.takeIf(String::isNotEmpty)?.let(ClipboardContent::Text) }
}

@OptIn(ExperimentalForeignApi::class)
private fun readBoundedImage(type: String?, data: NSData): ClipboardContent.Image? {
    if (data.length == 0uL) return null
    if (data.length > MAX_CLIPBOARD_IMAGE_BYTES.toULong()) throw ClipboardImageTooLargeException()
    val sourceData = CFDataCreate(null, data.bytes?.reinterpret(), data.length.toLong()) ?: return null
    try {
        val source = CGImageSourceCreateWithData(sourceData, null) ?: return null
        try {
            val properties = CGImageSourceCopyPropertiesAtIndex(source, 0uL, null) ?: return null
            try {
                val width = properties.dimension(kCGImagePropertyPixelWidth)
                val height = properties.dimension(kCGImagePropertyPixelHeight)
                if (width <= 0 || height <= 0) return null
                if (width > MAX_CLIPBOARD_IMAGE_PIXELS / height) throw ClipboardImageTooLargeException()
            } finally {
                CFRelease(properties)
            }
        } finally {
            CFRelease(source)
        }
    } finally {
        CFRelease(sourceData)
    }

    if (type == "public.jpeg") {
        return ClipboardContent.Image(data.toByteArray(), "clipboard.jpg", "image/jpeg")
    }
    val png = if (type == "public.png") data else UIImage.imageWithData(data)?.let(::UIImagePNGRepresentation)
    if (png == null || png.length == 0uL) return null
    if (png.length > MAX_CLIPBOARD_IMAGE_BYTES.toULong()) throw ClipboardImageTooLargeException()
    return ClipboardContent.Image(png.toByteArray(), "clipboard.png", "image/png")
}

@OptIn(ExperimentalForeignApi::class)
private fun CFDictionaryRef.dimension(key: CFStringRef?): Long = memScoped {
    val value = CFDictionaryGetValue(this@dimension, key)?.reinterpret<kotlinx.cinterop.COpaque>() ?: return@memScoped 0L
    val number = alloc<LongVar>()
    if (CFNumberGetValue(value.reinterpret(), kCFNumberSInt64Type, number.ptr)) number.value else 0L
}

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray = ByteArray(length.toInt()).also { bytes ->
    bytes.usePinned { pinned ->
        memcpy(pinned.addressOf(0), this@toByteArray.bytes, length)
    }
}

internal actual fun createClipboardPollReader(): suspend () -> ClipboardContent? = ::readClipboardContentForTransfer
