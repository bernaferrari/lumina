package com.lumina.ui.platform

sealed interface ClipboardContent {
    data class Text(val value: String) : ClipboardContent

    data class Image(val bytes: ByteArray, val fileName: String, val mimeType: String) : ClipboardContent {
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

internal const val MAX_CLIPBOARD_IMAGE_BYTES = 8 * 1024 * 1024
internal const val MAX_CLIPBOARD_IMAGE_PIXELS = 8_388_608L

internal class ClipboardImageTooLargeException : Exception()

/** Reads text or a bounded image using the platform clipboard. */
internal expect suspend fun readClipboardContentForTransfer(): ClipboardContent?

/** Each sync collector owns its reader and releases any cached image when it stops. */
internal expect fun createClipboardPollReader(): suspend () -> ClipboardContent?

/** Snapshot content rather than treating a 32-bit hash as an image identity. */
internal class ClipboardImageIdentity(bytes: ByteArray, private val mimeType: String) {
    private val bytes = bytes.copyOf()

    fun matches(bytes: ByteArray, mimeType: String): Boolean = this.mimeType == mimeType && this.bytes.contentEquals(bytes)
}
