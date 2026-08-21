package com.luminaflex.ui.viewmodel.session

/**
 * Pure helpers for session pointer / viewport math — extracted from [SessionViewModel]
 * for testability and to keep the VM focused on orchestration.
 */
object SessionInputMath {
    data class FramePoint(val x: Int, val y: Int)

    fun normalizedToFrame(normalizedX: Float, normalizedY: Float, width: Int, height: Int): FramePoint? {
        if (width <= 0 || height <= 0) return null
        val x = (normalizedX * width).toInt().coerceIn(0, width - 1)
        val y = (normalizedY * height).toInt().coerceIn(0, height - 1)
        return FramePoint(x, y)
    }

    fun trackpadDrag(
        cursorX: Float,
        cursorY: Float,
        deltaX: Float,
        deltaY: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        frameWidth: Int,
        frameHeight: Int,
    ): Pair<FramePoint, Pair<Float, Float>>? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        if (canvasWidth <= 0f || canvasHeight <= 0f) return null
        val scale = minOf(canvasWidth / frameWidth, canvasHeight / frameHeight).coerceAtLeast(0.001f)
        val deltaFrameX = (deltaX / scale).toInt()
        val deltaFrameY = (deltaY / scale).toInt()
        if (deltaFrameX == 0 && deltaFrameY == 0) return null
        val currentX = (cursorX * frameWidth).toInt()
        val currentY = (cursorY * frameHeight).toInt()
        val newX = (currentX + deltaFrameX).coerceIn(0, frameWidth - 1)
        val newY = (currentY + deltaFrameY).coerceIn(0, frameHeight - 1)
        return FramePoint(newX, newY) to (newX.toFloat() / frameWidth to newY.toFloat() / frameHeight)
    }

    /**
     * Map a pixel wheel/trackpad delta to remote scroll units.
     * [naturalScroll] flips vertical direction (macOS "natural" / iOS default).
     */
    fun mapScrollDelta(
        pixelDeltaX: Float,
        pixelDeltaY: Float,
        naturalScroll: Boolean,
        pixelsPerUnit: Float = 4f,
    ): Pair<Int, Int> {
        val scale = pixelsPerUnit.coerceAtLeast(0.001f)
        val dx = (pixelDeltaX / scale).toInt()
        val rawDy = (pixelDeltaY / scale).toInt()
        val dy = if (naturalScroll) -rawDy else rawDy
        return dx to dy
    }

    fun mapToFrameWithLetterbox(
        canvasX: Float,
        canvasY: Float,
        canvasWidth: Float,
        canvasHeight: Float,
        frameWidth: Int,
        frameHeight: Int,
    ): Pair<Float, Float>? {
        if (frameWidth <= 0 || frameHeight <= 0) return null
        if (canvasWidth <= 0f || canvasHeight <= 0f) return null
        val scale = minOf(canvasWidth / frameWidth, canvasHeight / frameHeight)
        val drawWidth = frameWidth * scale
        val drawHeight = frameHeight * scale
        val offsetX = (canvasWidth - drawWidth) / 2f
        val offsetY = (canvasHeight - drawHeight) / 2f
        if (drawWidth <= 0f || drawHeight <= 0f) return null
        val x = ((canvasX - offsetX) / drawWidth).coerceIn(0f, 1f)
        val y = ((canvasY - offsetY) / drawHeight).coerceIn(0f, 1f)
        return x to y
    }
}
