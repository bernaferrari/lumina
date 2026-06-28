package com.luminaflex.ui.components.session

import androidx.compose.ui.geometry.Size
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Unit tests for the pure gesture math in [SessionGestureHandler] (coordinate
 * transform + trackpad scroll). These lock the letterboxing/normalize behavior
 * the canvas pointer-input relies on.
 */
class SessionGestureHandlerTest {

    @Test
    fun mapToFrame_centers_a_square_frame_in_a_square_canvas() {
        val (x, y) = mapToFrame(50f, 50f, Size(100f, 100f), frameWidth = 100, frameHeight = 100)
        assertEquals(0.5f, x)
        assertEquals(0.5f, y)
    }

    @Test
    fun mapToFrame_normalizes_into_letterboxed_content() {
        // Wide canvas (200x100), square frame (100x100) -> content is centered
        // horizontally, so the frame occupies x in [50, 150].
        val (leftX, _) = mapToFrame(50f, 50f, Size(200f, 100f), 100, 100)
        val (centerX, centerY) = mapToFrame(100f, 50f, Size(200f, 100f), 100, 100)
        val (rightX, _) = mapToFrame(150f, 50f, Size(200f, 100f), 100, 100)
        assertEquals(0f, leftX)
        assertEquals(0.5f, centerX)
        assertEquals(1f, rightX)
        assertEquals(0.5f, centerY)
    }

    @Test
    fun mapToFrame_clamps_outside_the_frame_to_0_or_1() {
        val (minX, minY) = mapToFrame(0f, 0f, Size(200f, 100f), 100, 100)
        val (maxX, maxY) = mapToFrame(200f, 100f, Size(200f, 100f), 100, 100)
        assertEquals(0f, minX)
        assertEquals(0f, minY)
        assertEquals(1f, maxX)
        assertEquals(1f, maxY)
    }

    @Test
    fun computeTrackpadScroll_maps_roughly_four_pixels_per_tick() {
        val (x1, y1) = computeTrackpadScroll(dragAmountX = 4f, dragAmountY = -4f)
        assertEquals(1, x1)
        assertEquals(1, y1)

        val (x2, y2) = computeTrackpadScroll(dragAmountX = 8f, dragAmountY = -12f)
        assertEquals(2, x2)
        assertEquals(3, y2)
    }

    @Test
    fun computeTrackpadScroll_is_zero_for_sub_tick_drags() {
        val (x, y) = computeTrackpadScroll(dragAmountX = 0f, dragAmountY = 0f)
        assertEquals(0, x)
        assertEquals(0, y)
    }
}
