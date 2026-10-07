package com.lumina.ui.platform

private const val MAX_RECEIVED_EXPORT_LEAF_BYTES = 240

/** Keep friendly names and their extension within filesystem byte limits. */
internal fun receivedExportFileLeaf(name: String): String {
    val leaf = transferFileLeaf(name)
    if (leaf.encodeToByteArray().size <= MAX_RECEIVED_EXPORT_LEAF_BYTES) return leaf
    val dot = leaf.lastIndexOf('.').takeIf { it > 0 && it < leaf.lastIndex }
    val suffix = dot?.let { leaf.substring(it) }
        ?.takeIf { it.encodeToByteArray().size < MAX_RECEIVED_EXPORT_LEAF_BYTES }.orEmpty()
    val stem = if (suffix.isEmpty()) leaf else leaf.substring(0, dot!!)
    return stem.takeUtf8Bytes(MAX_RECEIVED_EXPORT_LEAF_BYTES - suffix.encodeToByteArray().size) + suffix
}

/** Iterate UTF-16 pairs once so the truncation cannot cut an emoji in half. */
private fun String.takeUtf8Bytes(limit: Int): String {
    var end = 0
    var bytes = 0
    while (end < length) {
        val first = this[end].code
        val pair = first in 0xD800..0xDBFF && end + 1 < length && this[end + 1].code in 0xDC00..0xDFFF
        val encodedBytes = when {
            pair -> 4
            first <= 0x7F -> 1
            first <= 0x7FF -> 2
            else -> 3
        }
        if (bytes + encodedBytes > limit) break
        bytes += encodedBytes
        end += if (pair) 2 else 1
    }
    return substring(0, end)
}
