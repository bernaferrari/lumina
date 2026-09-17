package com.luminaflex.ui.components.session

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.Image

internal actual fun decodeCompanionIconBytes(bytes: ByteArray, mimeType: String, maxDimension: Int): ImageBitmap? =
    runCatching {
        Image.makeFromEncoded(bytes).takeIf { it.width in 1..maxDimension && it.height in 1..maxDimension }?.toComposeImageBitmap()
    }.getOrNull()
