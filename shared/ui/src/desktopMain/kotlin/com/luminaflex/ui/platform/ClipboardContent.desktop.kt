package com.luminaflex.ui.platform

import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

actual fun readClipboardContent(): ClipboardContent? {
    val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    val transferable: Transferable = runCatching { clipboard.getContents(null) }.getOrNull()
        ?: return null

    val text = runCatching {
        transferable.takeIf { it.isDataFlavorSupported(DataFlavor.stringFlavor) }
            ?.getTransferData(DataFlavor.stringFlavor) as? String
    }.getOrNull()?.trim()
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
        if (!ImageIO.write(buffered, "png", output)) return null
        output.toByteArray()
    }
    return ClipboardContent.Image(
        bytes = bytes,
        fileName = "clipboard.png",
        mimeType = "image/png",
    )
}
