package com.luminaflex.ui.components.session

import androidx.compose.ui.graphics.ImageBitmap
import com.luminaflex.engine.protocol.DesktopCompanionAsset

internal fun decodeCompanionIcon(base64: String, mimeType: String, width: Int, height: Int): ImageBitmap? =
    decodeCompanionAsset(base64, mimeType, width, height, 64, 32 * 1024)

internal fun decodeCompanionPreview(asset: DesktopCompanionAsset): ImageBitmap? =
    decodeCompanionAsset(asset.dataBase64, asset.mimeType, asset.width, asset.height, 512, 192 * 1024)

private fun decodeCompanionAsset(
    base64: String,
    mimeType: String,
    width: Int,
    height: Int,
    maxDimension: Int,
    maxBytes: Int,
): ImageBitmap? {
    if (mimeType != "image/png" ||
        width !in 1..maxDimension ||
        height !in 1..maxDimension ||
        base64.length > ((maxBytes + 2) / 3) * 4
    ) {
        return null
    }
    val bytes = runCatching { kotlin.io.encoding.Base64.decode(base64) }.getOrNull() ?: return null
    if (bytes.isEmpty() || bytes.size > maxBytes) return null
    return decodeCompanionIconBytes(bytes, mimeType, maxDimension)
}

internal expect fun decodeCompanionIconBytes(bytes: ByteArray, mimeType: String, maxDimension: Int): ImageBitmap?
