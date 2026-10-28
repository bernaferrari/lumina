package com.lumina.ui.components.session

import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerIcon
import com.lumina.engine.protocol.RemoteCursorShape

internal actual fun remoteSystemCursor(shape: RemoteCursorShape): PointerIcon? = null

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

internal actual fun embeddedRemoteSystemCursor(): PointerIcon? = null
