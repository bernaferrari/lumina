package com.lumina.ui.platform

import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import javax.imageio.ImageIO

actual fun readClipboardText(): String? = runCatching {
    Toolkit.getDefaultToolkit().systemClipboard.getData(DataFlavor.stringFlavor) as? String
}.getOrNull()

actual fun writeClipboardText(text: String, sensitive: Boolean) {
    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
}

actual fun writeClipboardContent(content: ClipboardContent) {
    when (content) {
        is ClipboardContent.Text -> writeClipboardText(content.value)
        is ClipboardContent.Image -> {
            val image = ImageIO.read(content.bytes.inputStream()) ?: return
            val transferable = object : Transferable {
                override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)

                override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor

                override fun getTransferData(flavor: DataFlavor): Any {
                    if (flavor != DataFlavor.imageFlavor) {
                        throw UnsupportedFlavorException(flavor)
                    }
                    return image
                }
            }
            Toolkit.getDefaultToolkit().systemClipboard.setContents(transferable, null)
        }
    }
}

internal actual val systemConfirmsCopies: Boolean = false
