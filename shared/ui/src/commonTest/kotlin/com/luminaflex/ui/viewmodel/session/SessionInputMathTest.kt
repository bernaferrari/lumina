package com.luminaflex.ui.viewmodel.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SessionInputMathTest {
    @Test
    fun normalizedToFrame_clamps_edges() {
        val origin = SessionInputMath.normalizedToFrame(0f, 0f, 1920, 1080)
        assertNotNull(origin)
        assertEquals(0, origin.x)
        assertEquals(0, origin.y)

        val far = SessionInputMath.normalizedToFrame(1f, 1f, 1920, 1080)
        assertNotNull(far)
        assertEquals(1919, far.x)
        assertEquals(1079, far.y)
    }

    @Test
    fun normalizedToFrame_rejects_empty_frame() {
        assertNull(SessionInputMath.normalizedToFrame(0.5f, 0.5f, 0, 1080))
    }

    @Test
    fun trackpadDrag_moves_cursor_in_frame_space() {
        val result =
            SessionInputMath.trackpadDrag(
                cursorX = 0.5f,
                cursorY = 0.5f,
                deltaX = 10f,
                deltaY = 0f,
                canvasWidth = 1920f,
                canvasHeight = 1080f,
                frameWidth = 1920,
                frameHeight = 1080,
            )
        assertNotNull(result)
        val (point, norm) = result
        assertEquals(970, point.x) // 960 + 10 at 1:1 scale
        assertEquals(540, point.y)
        assertEquals(970f / 1920f, norm.first)
    }

    @Test
    fun mapScrollDelta_pixel_precise_trackpad() {
        val (dx, dy) = SessionInputMath.mapScrollDelta(1f, -7f, naturalScroll = false, pixelsPerUnit = 1f)
        assertEquals(1, dx)
        assertEquals(-7, dy)
    }
}
