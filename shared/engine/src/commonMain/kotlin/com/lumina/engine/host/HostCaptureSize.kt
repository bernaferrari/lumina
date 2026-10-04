package com.lumina.engine.host

import kotlin.math.floor
import kotlin.math.min

/** Fit the complete screen within the accepted picture bounds; YUV420 needs even dimensions. */
internal fun hostCaptureSize(sourceWidth: Int, sourceHeight: Int, maxWidth: Int, maxHeight: Int): Pair<Int, Int> {
    require(sourceWidth >= 2 && sourceHeight >= 2 && maxWidth >= 2 && maxHeight >= 2)
    val scale = min(1.0, min(maxWidth.toDouble() / sourceWidth, maxHeight.toDouble() / sourceHeight))
    return (floor(sourceWidth * scale / 2).toInt() * 2).coerceAtLeast(2) to
        (floor(sourceHeight * scale / 2).toInt() * 2).coerceAtLeast(2)
}
