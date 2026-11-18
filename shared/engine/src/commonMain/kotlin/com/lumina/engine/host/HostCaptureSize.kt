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


/** Coordinates are admitted only after a viewer has presented this capture geometry. */
internal data class HostCaptureInputGeometry(
    val width: Int,
    val height: Int,
    val displayWidth: Int,
    val displayHeight: Int,
    val firstFrameUs: Long,
) {
    fun accepts(timestampUs: Long?): Boolean = timestampUs != null && timestampUs >= firstFrameUs

    fun pointer(x: Int, y: Int): Pair<Int, Int> =
        mapAxis(x, width, displayWidth) to mapAxis(y, height, displayHeight)

    fun touch(x: Float, y: Float): Pair<Int, Int> =
        (x.coerceIn(0f, 1f) * (displayWidth - 1)).toInt() to (y.coerceIn(0f, 1f) * (displayHeight - 1)).toInt()

    private fun mapAxis(value: Int, source: Int, target: Int): Int =
        (value.coerceIn(0, source - 1).toLong() * (target - 1) / (source - 1).coerceAtLeast(1)).toInt()
}
