package com.lumina.ui.platform

import java.awt.Toolkit
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException

actual fun copyScreenshotPng(width: Int, height: Int, rgba: ByteArray, stride: Int): Boolean = runCatching {
    copyDesktopScreenshot(width, height, rgba, stride, Toolkit.getDefaultToolkit().systemClipboard)
}.getOrDefault(false)

/** Uses an image flavor directly, without encoding PNG and decoding it again. */
internal fun copyDesktopScreenshot(width: Int, height: Int, rgba: ByteArray, stride: Int, clipboard: Clipboard): Boolean {
    val image = desktopScreenshotImage(width, height, rgba, stride) ?: return false
    val contents = object : Transferable {
        override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)
        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor
        override fun getTransferData(flavor: DataFlavor): Any {
            if (!isDataFlavorSupported(flavor)) throw UnsupportedFlavorException(flavor)
            return image
        }
    }
    clipboard.setContents(contents, null)
    return true
}
