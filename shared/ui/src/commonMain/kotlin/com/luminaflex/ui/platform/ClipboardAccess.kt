package com.luminaflex.ui.platform

expect fun readClipboardText(): String?

expect fun writeClipboardText(text: String)

/** Writes text or an image to the system clipboard. */
expect fun writeClipboardContent(content: ClipboardContent)
