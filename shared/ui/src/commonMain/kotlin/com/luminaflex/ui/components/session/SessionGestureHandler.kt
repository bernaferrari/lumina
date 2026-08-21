package com.luminaflex.ui.components.session

import androidx.compose.ui.geometry.Size

/**
 * Pure, side-effect-free gesture math for the session video canvas. Extracted
 * from the inline pointer-input blocks of the former `VideoFrameCanvas` so it is
 * unit-testable: no [androidx.compose.runtime.Composable], no captured state —
 * just coordinate transforms and clamp/scroll arithmetic.
 */

/**
 * Map a canvas-space point into normalized `[0,1]` frame coordinates, accounting
 * for the letterboxed (fit-center) placement of the frame inside the canvas.
 */
internal fun mapToFrame(x: Float, y: Float, canvasSize: Size, frameWidth: Int, frameHeight: Int): Pair<Float, Float> {
    val scale = minOf(canvasSize.width / frameWidth, canvasSize.height / frameHeight)
    val drawWidth = frameWidth * scale
    val drawHeight = frameHeight * scale
    val offsetX = (canvasSize.width - drawWidth) / 2f
    val offsetY = (canvasSize.height - drawHeight) / 2f
    val normalizedX = ((x - offsetX) / drawWidth).coerceIn(0f, 1f)
    val normalizedY = ((y - offsetY) / drawHeight).coerceIn(0f, 1f)
    return normalizedX to normalizedY
}

/**
 * Convert a trackpad drag delta (px) into integer scroll ticks, using the same
 * ~4px-per-tick mapping as the legacy inline handler. Returns `(scrollX, scrollY)`.
 */
internal fun computeTrackpadScroll(
    dragAmountX: Float,
    dragAmountY: Float,
    naturalScroll: Boolean = true,
): Pair<Int, Int> {
    return com.luminaflex.ui.viewmodel.session.SessionInputMath.mapScrollDelta(
        pixelDeltaX = dragAmountX,
        pixelDeltaY = dragAmountY,
        naturalScroll = naturalScroll,
        pixelsPerUnit = 4f,
    )
}
