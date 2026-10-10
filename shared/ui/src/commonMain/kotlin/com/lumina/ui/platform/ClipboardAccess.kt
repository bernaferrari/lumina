package com.lumina.ui.platform

expect fun readClipboardText(): String?

expect fun writeClipboardText(text: String)

/** Writes text or an image to the system clipboard. */
expect fun writeClipboardContent(content: ClipboardContent)

/** True where the system itself confirms a copy (Android 13+), so the app stays quiet. */
internal expect val systemConfirmsCopies: Boolean
