package com.luminaflex.ui.components.session

import androidx.compose.ui.graphics.ImageBitmap
import com.luminaflex.engine.protocol.DesktopCompanionAsset

internal const val COMPANION_ASSET_CACHE_MAX_ENTRIES = 16
internal const val COMPANION_ASSET_CACHE_MAX_INPUT_BYTES = 512L * 1024L
internal const val COMPANION_ASSET_CACHE_MAX_DECODED_BYTES = 4L * 1024L * 1024L

private const val COMPANION_ASSET_BYTES_PER_PIXEL = 4L

private data class CompanionAssetCacheKey(
    val dataBase64: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val maxDimension: Int,
    val maxBytes: Int,
)

private data class CompanionAssetCacheEntry(
    val key: CompanionAssetCacheKey,
    val bitmap: ImageBitmap,
    val inputBytes: Long,
    val decodedBytes: Long,
)

private class CompanionAssetBitmapCache {
    private val entries = mutableListOf<CompanionAssetCacheEntry>()
    private var inputBytes = 0L
    private var decodedBytes = 0L

    val entryCount: Int get() = entries.size
    val totalInputBytes: Long get() = inputBytes
    val totalDecodedBytes: Long get() = decodedBytes

    fun get(key: CompanionAssetCacheKey): ImageBitmap? {
        val index = entries.indexOfFirst { it.key == key }
        if (index < 0) return null
        val entry = entries.removeAt(index)
        entries += entry
        return entry.bitmap
    }

    fun put(key: CompanionAssetCacheKey, bitmap: ImageBitmap, inputBytes: Long, decodedBytes: Long) {
        if (inputBytes <= 0L ||
            decodedBytes <= 0L ||
            inputBytes > COMPANION_ASSET_CACHE_MAX_INPUT_BYTES ||
            decodedBytes > COMPANION_ASSET_CACHE_MAX_DECODED_BYTES
        ) {
            return
        }

        val existingIndex = entries.indexOfFirst { it.key == key }
        if (existingIndex >= 0) {
            val existing = entries.removeAt(existingIndex)
            this.inputBytes -= existing.inputBytes
            this.decodedBytes -= existing.decodedBytes
        }

        while (entries.isNotEmpty() &&
            (
                entries.size >= COMPANION_ASSET_CACHE_MAX_ENTRIES ||
                    this.inputBytes + inputBytes > COMPANION_ASSET_CACHE_MAX_INPUT_BYTES ||
                    this.decodedBytes + decodedBytes > COMPANION_ASSET_CACHE_MAX_DECODED_BYTES
                )
        ) {
            val oldest = entries.removeAt(0)
            this.inputBytes -= oldest.inputBytes
            this.decodedBytes -= oldest.decodedBytes
        }

        entries += CompanionAssetCacheEntry(key, bitmap, inputBytes, decodedBytes)
        this.inputBytes += inputBytes
        this.decodedBytes += decodedBytes
    }

    fun clear() {
        entries.clear()
        inputBytes = 0L
        decodedBytes = 0L
    }
}

private val companionAssetBitmapCache = CompanionAssetBitmapCache()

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

    val cacheKey = CompanionAssetCacheKey(base64, mimeType, width, height, maxDimension, maxBytes)
    companionAssetBitmapCache.get(cacheKey)?.let { return it }

    val bytes = runCatching { kotlin.io.encoding.Base64.decode(base64) }.getOrNull() ?: return null
    if (bytes.isEmpty() || bytes.size > maxBytes) return null
    val bitmap = decodeCompanionIconBytes(bytes, mimeType, maxDimension) ?: return null
    val decodedBytes = bitmap.width.toLong().checkedTimes(bitmap.height.toLong())?.checkedTimes(COMPANION_ASSET_BYTES_PER_PIXEL)
        ?: return bitmap
    companionAssetBitmapCache.put(cacheKey, bitmap, bytes.size.toLong(), decodedBytes)
    return bitmap
}

private fun Long.checkedTimes(value: Long): Long? =
    if (this < 0L || value < 0L || (value != 0L && this > Long.MAX_VALUE / value)) null else this * value

internal fun clearCompanionAssetBitmapCacheForTest() = companionAssetBitmapCache.clear()

internal fun companionAssetBitmapCacheEntryCountForTest(): Int = companionAssetBitmapCache.entryCount

internal fun companionAssetBitmapCacheInputBytesForTest(): Long = companionAssetBitmapCache.totalInputBytes

internal fun companionAssetBitmapCacheDecodedBytesForTest(): Long = companionAssetBitmapCache.totalDecodedBytes

internal expect fun decodeCompanionIconBytes(bytes: ByteArray, mimeType: String, maxDimension: Int): ImageBitmap?
