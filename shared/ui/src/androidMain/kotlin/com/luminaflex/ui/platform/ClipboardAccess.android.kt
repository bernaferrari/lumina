package com.luminaflex.ui.platform

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

internal var clipboardContext: Context? = null

fun initClipboardContext(context: Context) {
    clipboardContext = context.applicationContext
}

actual fun readClipboardText(): String? {
    val context = clipboardContext ?: return null
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = manager?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}

actual fun writeClipboardText(text: String) {
    val context = clipboardContext ?: return
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    manager.setPrimaryClip(ClipData.newPlainText("lumina", text))
}