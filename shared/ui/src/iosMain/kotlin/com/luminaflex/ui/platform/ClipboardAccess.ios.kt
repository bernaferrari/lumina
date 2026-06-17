package com.luminaflex.ui.platform

import platform.UIKit.UIPasteboard

actual fun readClipboardText(): String? = UIPasteboard.generalPasteboard.string

actual fun writeClipboardText(text: String) {
    UIPasteboard.generalPasteboard.string = text
}