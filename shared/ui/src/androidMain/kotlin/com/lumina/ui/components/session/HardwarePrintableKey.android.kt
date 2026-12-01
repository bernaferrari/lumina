package com.lumina.ui.components.session

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.utf16CodePoint
import com.lumina.ui.platform.sunshineTypedText

internal actual fun KeyEvent.remoteHardwarePrintable(): String? {
    if (nativeKeyEvent.flags and android.view.KeyEvent.FLAG_SOFT_KEYBOARD != 0) return null
    val codePoint = utf16CodePoint
    if (codePoint <= 0 || codePoint and Int.MIN_VALUE != 0) return null
    return sunshineTypedText(codePoint)
}
