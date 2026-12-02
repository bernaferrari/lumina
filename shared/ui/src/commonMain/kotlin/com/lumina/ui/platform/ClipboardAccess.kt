package com.lumina.ui.platform

expect fun readClipboardText(): String?

fun writeClipboardText(text: String) = writeClipboardText(text, sensitive = false)

expect fun writeClipboardText(text: String, sensitive: Boolean)

/** Writes text or an image to the system clipboard. */
expect fun writeClipboardContent(content: ClipboardContent)

/** True where the system itself confirms a copy (Android 13+), so the app stays quiet. */
internal expect val systemConfirmsCopies: Boolean
