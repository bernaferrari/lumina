package com.luminaflex.ui.platform

sealed interface ClipboardContent {
    data class Text(val value: String) : ClipboardContent

    data class Image(
        val bytes: ByteArray,
        val fileName: String,
        val mimeType: String,
    ) : ClipboardContent {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Image) return false
            return bytes.contentEquals(other.bytes) &&
                fileName == other.fileName &&
                mimeType == other.mimeType
        }

        override fun hashCode(): Int {
            var result = bytes.contentHashCode()
            result = 31 * result + fileName.hashCode()
            result = 31 * result + mimeType.hashCode()
            return result
        }
    }
}

/** Reads text or an image from the system clipboard, if available. */
expect fun readClipboardContent(): ClipboardContent?