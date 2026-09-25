package com.lumina.ui.screens

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionViewportCameraTest {
    private val size = IntSize(1000, 600)
    private val center = Offset(500f, 300f)

    private fun screen(point: Offset, pan: Offset, zoom: Float) = center + (point - center) * zoom + pan

    @Test fun panNeverRevealsBeyondThePictureEdges() {
        assertEquals(Offset(500f, 300f), clampPan(Offset(9_000f, 9_000f), 2f, size))
        assertEquals(Offset(-500f, -300f), clampPan(Offset(-9_000f, -9_000f), 2f, size))
        assertEquals(Offset.Zero, clampPan(Offset(40f, -40f), 1f, size), "At 1x the picture cannot move")
    }

    @Test fun cameraHoldsStillWhileTheCursorIsInTheMiddle() {
        assertEquals(Offset.Zero, followPan(center, Offset.Zero, 2f, size))
        assertEquals(Offset.Zero, followPan(Offset(560f, 330f), Offset.Zero, 2f, size))
    }

    @Test fun cameraFollowsTheCursorToTheEdgeAndKeepsItInView() {
        val cursor = Offset(800f, 400f)
        val pan = followPan(cursor, Offset.Zero, 2f, size)
        val onScreen = screen(cursor, pan, 2f)
        assertEquals(1000f * 0.82f, onScreen.x, 0.5f, "Cursor sits at the right margin, not off-screen")
        assertEquals(600f * 0.82f, onScreen.y, 0.5f, "Cursor sits at the bottom margin")
    }

    @Test fun cameraStopsAtThePictureEdgeEvenForACursorInTheCorner() {
        val pan = followPan(Offset(1000f, 600f), Offset.Zero, 2f, size)
        assertEquals(Offset(-500f, -300f), pan)
    }
}
