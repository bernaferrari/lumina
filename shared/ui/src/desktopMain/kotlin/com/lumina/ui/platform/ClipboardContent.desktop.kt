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

private fun systemClipboardContents(): Transferable? {
    val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    return runCatching { clipboard.getContents(null) }.getOrNull()
}

/** Read a platform Transferable without normalizing the user's text. */
internal fun readDesktopClipboardContent(
    transferable: Transferable,
    encodeImage: (BufferedImage) -> ClipboardContent.Image? = ::encodeClipboardPng,
): ClipboardContent? {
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

    return encodeImage(buffered)
}

private fun encodeClipboardPng(buffered: BufferedImage): ClipboardContent.Image? {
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
    withContext(Dispatchers.IO) { systemClipboardContents()?.let { readDesktopClipboardContent(it) } }

internal actual fun createClipboardPollReader(): suspend () -> ClipboardContent? {
    val reader = DesktopClipboardPollReader()
    return { withContext(Dispatchers.IO) { systemClipboardContents()?.let(reader::read) } }
}

internal class DesktopClipboardPollReader(
    private val encode: (BufferedImage) -> ClipboardContent.Image? = ::encodeClipboardPng,
) {
    // AWT can supply a fresh Transferable or BufferedImage for the same clipboard contents.
    // Keep a private pixel snapshot so reused, mutable image instances are handled as well.
    private var previous: BufferedImage? = null

    fun read(contents: Transferable): ClipboardContent? {
        val content = readDesktopClipboardContent(contents) { image ->
            if (previous?.hasSamePixels(image) == true) return@readDesktopClipboardContent null
            val raster = image.raster.createCompatibleWritableRaster(image.width, image.height)
            raster.setDataElements(0, 0, image.raster)
            val snapshot = BufferedImage(image.colorModel, raster, image.isAlphaPremultiplied, null)
            encode(snapshot)?.also { previous = snapshot }
        }
        if (content is ClipboardContent.Text) previous = null
        return content
    }

    private fun BufferedImage.hasSamePixels(other: BufferedImage): Boolean {
        if (width != other.width || height != other.height || colorModel != other.colorModel) return false
        if (raster.transferType != other.raster.transferType || raster.numDataElements != other.raster.numDataElements) return false
        var savedRow: Any? = null
        var currentRow: Any? = null
        for (y in 0 until height) {
            savedRow = raster.getDataElements(0, y, width, 1, savedRow)
            currentRow = other.raster.getDataElements(0, y, width, 1, currentRow)
            if (!java.util.Objects.deepEquals(savedRow, currentRow)) return false
        }
        return true
    }
}
