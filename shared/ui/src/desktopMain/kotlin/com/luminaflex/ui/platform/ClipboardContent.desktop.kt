package com.luminaflex.ui.platform

actual fun readClipboardContent(): ClipboardContent? {
    val text = readClipboardText()?.trim()
    return text?.takeIf { it.isNotEmpty() }?.let { ClipboardContent.Text(it) }
}