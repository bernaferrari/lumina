package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.DesktopCompanionAsset
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Random
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.test.*

class CompanionAssetBitmapTest {
    @Test fun previewAcceptsRealImageLargerThanIconBudget() {
        val random = Random(42)
        val source = BufferedImage(128, 128, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 128) for (x in 0 until 128) source.setRGB(x, y, random.nextInt())
        val output = ByteArrayOutputStream()
        ImageIO.write(source, "png", output)
        val bytes = output.toByteArray()
        assertTrue(bytes.size > 32 * 1024)
        val asset = DesktopCompanionAsset("visible_window_crop", "image/png", Base64.encode(bytes), 128, 128)
        assertNotNull(decodeCompanionPreview(asset))
        assertNull(decodeCompanionIcon(asset.dataBase64, asset.mimeType, 64, 64))
    }

    @Test fun malformedOrOversizedAssetsAreRejected() {
        assertNull(decodeCompanionPreview(DesktopCompanionAsset("visible_window_crop", "image/png", "not base64!", 40, 40)))
        assertNull(decodeCompanionPreview(DesktopCompanionAsset("visible_window_crop", "image/png", "", 513, 40)))
        assertNull(decodeCompanionIcon("AAAA", "image/svg+xml", 16, 16))
    }
}
