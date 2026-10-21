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

    @Test fun cameraKeepsTheCursorInTheMiddle() {
        assertEquals(Offset.Zero, followPan(center, 2f, size))
        val cursor = Offset(560f, 330f)
        assertEquals(center, screen(cursor, followPan(cursor, 2f, size), 2f))
        val farther = Offset(700f, 400f)
        assertEquals(center, screen(farther, followPan(farther, 2f, size), 2f))
    }

    @Test fun cameraStopsAtThePictureEdgeEvenForACursorInTheCorner() {
        val pan = followPan(Offset(1000f, 600f), 2f, size)
        assertEquals(Offset(-500f, -300f), pan)
    }
}
