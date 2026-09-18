package com.luminaflex.ui.platform

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ScreenshotPlatformIosTest {
    @Test
    fun saverRejectsBuffersThatDoNotMatchTheDeclaredStride() {
        assertNull(saveScreenshotPng(width = 2, height = 2, rgba = ByteArray(4), stride = 8))
    }

    @Test
    fun imageClipboardRemainsExplicitlyUnsupported() {
        assertFalse(copyScreenshotPng(width = 1, height = 1, rgba = ByteArray(4), stride = 4))
    }
}
