package com.lumina.engine.gliff

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GliffFrameWindowTest {
    @Test fun presentationAcknowledgesOnlyFramesActuallyReached() {
        val window = GliffFrameWindow()
        repeat(4) { window.add((it + 1) * 10L, (it + 1).toLong()) }
        assertTrue(window.isFull)
        assertNull(window.presented(9))
        assertEquals(2L, window.presented(20))
        assertFalse(window.isFull)
        assertEquals(4L, window.presented(40))
        assertTrue(window.isEmpty)
    }

    @Test fun recoveryReleasesTheLastOutstandingFrame() {
        val window = GliffFrameWindow()
        window.add(10, 7)
        window.add(20, 8)
        assertEquals(8L, window.releaseLatest())
        assertTrue(window.isEmpty)
        assertNull(window.presented(20))
    }
}
