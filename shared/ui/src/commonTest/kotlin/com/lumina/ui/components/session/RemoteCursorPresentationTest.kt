package com.lumina.ui.components.session

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteCursorPresentationTest {
    @Test fun letterboxingAndOuterEdgesKeepTheLocalPointer() {
        // 2:1 video in a square: top and bottom quarters are local letterboxing.
        assertFalse(cursorInsideImage(200f, 99f, 400, 400, 800, 400))
        assertTrue(cursorInsideImage(200f, 100f, 400, 400, 800, 400))
        assertTrue(cursorInsideImage(399f, 299f, 400, 400, 800, 400))
        assertFalse(cursorInsideImage(400f, 299f, 400, 400, 800, 400))
        assertFalse(cursorInsideImage(200f, 300f, 400, 400, 800, 400))
        assertFalse(cursorInsideImage(Float.NaN, 200f, 400, 400, 800, 400))
    }
}
