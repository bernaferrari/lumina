package com.lumina.ui.platform

import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ScreenshotClipboardTest {
    @Test fun screenshotCopiesAnImageWithExactPixelsAndRowStride() {
        val clipboard = Clipboard("screenshot-test")
        val rgba = byteArrayOf(
            -1, 0, 0, -1, 0, -1, 0, -1, 0, 0, 0, 0,
            0, 0, -1, -1, -1, -1, -1, -1,
        )
        assertTrue(copyDesktopScreenshot(2, 2, rgba, 12, clipboard))
        val image = clipboard.getData(DataFlavor.imageFlavor) as BufferedImage
        assertEquals(0xffff0000.toInt(), image.getRGB(0, 0))
        assertEquals(0xff00ff00.toInt(), image.getRGB(1, 0))
        assertEquals(0xff0000ff.toInt(), image.getRGB(0, 1))
        assertEquals(0xffffffff.toInt(), image.getRGB(1, 1))
    }

    @Test fun invalidScreenshotCannotOverwriteExistingClipboardContent() {
        val clipboard = Clipboard("screenshot-test")
        clipboard.setContents(StringSelection("keep this"), null)
        for ((width, height, stride) in listOf(Triple(2, 2, 8), Triple(Int.MAX_VALUE, 1, 4), Triple(1, -1, 4))) {
            assertFalse(copyDesktopScreenshot(width, height, ByteArray(4), stride, clipboard))
            assertEquals("keep this", clipboard.getData(DataFlavor.stringFlavor))
        }
    }
}
