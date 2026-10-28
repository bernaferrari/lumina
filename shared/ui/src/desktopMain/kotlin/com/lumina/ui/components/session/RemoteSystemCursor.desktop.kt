package com.lumina.ui.components.session

import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import com.lumina.engine.protocol.RemoteCursorShape
import java.awt.Point
import java.awt.Toolkit
import java.awt.image.BufferedImage

internal actual fun remoteSystemCursor(shape: RemoteCursorShape): PointerIcon? = runCatching {
    if (!cursorHasVisiblePixels(shape)) return null
    val toolkit = Toolkit.getDefaultToolkit()
    val best = toolkit.getBestCursorSize(shape.width, shape.height)
    if (best.width <= 0 || best.height <= 0) return null
    val image = BufferedImage(shape.width, shape.height, BufferedImage.TYPE_INT_ARGB)
    val pixels = IntArray(shape.width * shape.height) { i ->
        val j = i * 4
        ((shape.rgba[j + 3].toInt() and 255) shl 24) or
            ((shape.rgba[j].toInt() and 255) shl 16) or
            ((shape.rgba[j + 1].toInt() and 255) shl 8) or (shape.rgba[j + 2].toInt() and 255)
    }
    image.setRGB(0, 0, shape.width, shape.height, pixels, 0, shape.width)
    PointerIcon(toolkit.createCustomCursor(image, Point(shape.hotspotX, shape.hotspotY), "Remote cursor"))
}.getOrNull()

/** The pointer keeps its transparency; video frames are opaque, pointers are not. */
internal actual fun remoteCursorBitmap(shape: RemoteCursorShape): androidx.compose.ui.graphics.ImageBitmap? = runCatching {
    org.jetbrains.skia.Image.makeRaster(
        org.jetbrains.skia.ImageInfo(
            shape.width,
            shape.height,
            org.jetbrains.skia.ColorType.RGBA_8888,
            org.jetbrains.skia.ColorAlphaType.UNPREMUL,
        ),
        shape.rgba,
        shape.width * 4,
    ).toComposeImageBitmap()
}.getOrNull()

internal actual fun embeddedRemoteSystemCursor(): PointerIcon? = runCatching {
    val toolkit = Toolkit.getDefaultToolkit()
    val best = toolkit.getBestCursorSize(1, 1)
    if (best.width <= 0 || best.height <= 0) return null
    PointerIcon(
        toolkit.createCustomCursor(
            BufferedImage(best.width, best.height, BufferedImage.TYPE_INT_ARGB),
            Point(0, 0),
            "Embedded remote cursor",
        ),
    )
}.getOrNull()
