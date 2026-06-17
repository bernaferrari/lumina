package com.luminaflex.ui.platform

expect fun readClipboardText(): String?

expect fun writeClipboardText(text: String)