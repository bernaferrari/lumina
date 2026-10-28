package com.lumina.ui.components.session

import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import com.lumina.engine.protocol.RemoteCursorShape

internal actual fun remoteSystemCursor(shape: RemoteCursorShape): PointerIcon? = null

/** The pointer keeps its transparency; video frames are opaque, pointers are not. */
internal actual fun remoteCursorBitmap(shape: RemoteCursorShape): androidx.compose.ui.graphics.ImageBitmap? {
    if (shape.width <= 0 || shape.height <= 0 || shape.rgba.size < shape.width * shape.height * 4) return null
    val pixels = IntArray(shape.width * shape.height) { i ->
        val o = i * 4
        ((shape.rgba[o + 3].toInt() and 0xFF) shl 24) or
            ((shape.rgba[o].toInt() and 0xFF) shl 16) or
            ((shape.rgba[o + 1].toInt() and 0xFF) shl 8) or
            (shape.rgba[o + 2].toInt() and 0xFF)
    }
    // createBitmap takes straight (unpremultiplied) colors and premultiplies them itself.
    return android.graphics.Bitmap.createBitmap(pixels, shape.width, shape.height, android.graphics.Bitmap.Config.ARGB_8888)
        .asImageBitmap()
}

internal actual fun embeddedRemoteSystemCursor(): PointerIcon? = PointerIcon(android.view.PointerIcon.TYPE_NULL)
