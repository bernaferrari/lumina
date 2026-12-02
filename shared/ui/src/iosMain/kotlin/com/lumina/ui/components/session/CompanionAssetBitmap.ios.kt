package com.lumina.ui.components.session

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image

internal actual fun decodeRasterBitmap(bytes: ByteArray, maxWidth: Int, maxHeight: Int): ImageBitmap? = runCatching {
    Image.makeFromEncoded(bytes).takeIf { it.width in 1..maxWidth && it.height in 1..maxHeight }?.toComposeImageBitmap()
}.getOrNull()
