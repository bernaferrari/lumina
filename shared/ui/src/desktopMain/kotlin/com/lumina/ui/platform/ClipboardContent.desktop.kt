package com.lumina.ui.platform

import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageOutputStream

actual fun readClipboardContent(): ClipboardContent? = runCatching { readDesktopClipboardContent() }.getOrNull()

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

    val buffered = when (image) {
        is BufferedImage -> image
        else -> {
            val converted = BufferedImage(image.getWidth(null), image.getHeight(null), BufferedImage.TYPE_INT_ARGB)
            val graphics = converted.createGraphics()
            graphics.drawImage(image, 0, 0, null)
            graphics.dispose()
            converted
        }
    }

    val bytes = ByteArrayOutputStream().use { output ->
        // Own a memory stream explicitly: ImageIO's automatic disk-cache stream
        // registers a JVM shutdown closer that can race active clipboard reads.
        MemoryCacheImageOutputStream(output).use { stream ->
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

internal actual suspend fun readClipboardContentForTransfer(): ClipboardContent? = readClipboardContent()
