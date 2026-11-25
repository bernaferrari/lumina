package com.lumina.ui.platform

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageOutputStream

private fun readDesktopClipboardContent(): ClipboardContent? {
    val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    val transferable: Transferable = runCatching { clipboard.getContents(null) }.getOrNull()
        ?: return null
    return readDesktopClipboardContent(transferable)
}

/** Read a platform Transferable without normalizing the user's text. */
internal fun readDesktopClipboardContent(transferable: Transferable): ClipboardContent? {
    val text = runCatching {
        transferable.takeIf { it.isDataFlavorSupported(DataFlavor.stringFlavor) }
            ?.getTransferData(DataFlavor.stringFlavor) as? String
    }.getOrNull()
    if (!text.isNullOrEmpty()) {
        return ClipboardContent.Text(text)
    }

    val image = runCatching {
        when {
            transferable.isDataFlavorSupported(DataFlavor.imageFlavor) ->
                transferable.getTransferData(DataFlavor.imageFlavor) as? Image
            else -> null
        }
    }.getOrNull() ?: return null

    val width = image.getWidth(null)
    val height = image.getHeight(null)
    if (width <= 0 || height <= 0) return null
    if (width.toLong() * height > MAX_CLIPBOARD_IMAGE_PIXELS) throw ClipboardImageTooLargeException()

    val buffered = when (image) {
        is BufferedImage -> image
        else -> {
            val converted = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            val graphics = converted.createGraphics()
            try {
                if (!graphics.drawImage(image, 0, 0, null)) return null
            } finally {
                graphics.dispose()
            }
            converted
        }
    }

    val bytes = ByteArrayOutputStream().use { output ->
        // Own a memory stream explicitly: ImageIO's automatic disk-cache stream
        // registers a JVM shutdown closer that can race active clipboard reads.
        ClipboardPngOutput(output).use { stream ->
            if (!ImageIO.write(buffered, "png", stream)) return null
            stream.flush()
        }
        output.toByteArray()
    }
    return ClipboardContent.Image(
        bytes = bytes,
        fileName = "clipboard.png",
        mimeType = "image/png",
    )
}

private class ClipboardPngOutput(output: ByteArrayOutputStream) : MemoryCacheImageOutputStream(output) {
    override fun write(value: Int) {
        requireCapacity(1)
        super.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        requireCapacity(length)
        super.write(bytes, offset, length)
    }

    private fun requireCapacity(count: Int) {
        if (count > MAX_CLIPBOARD_IMAGE_BYTES - streamPosition) throw ClipboardImageTooLargeException()
    }
}

internal actual suspend fun readClipboardContentForTransfer(): ClipboardContent? =
    withContext(Dispatchers.IO) { readDesktopClipboardContent() }
