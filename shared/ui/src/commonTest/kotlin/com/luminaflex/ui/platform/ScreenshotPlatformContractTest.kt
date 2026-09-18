package com.luminaflex.ui.platform

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull

class ScreenshotPlatformContractTest {
    @Test
    fun rejectsMalformedScreenshotBuffersBeforeEncoding() {
        assertNull(saveScreenshotPng(width = 0, height = 2, rgba = ByteArray(16), stride = 8))
        assertNull(saveScreenshotPng(width = 2, height = 2, rgba = ByteArray(16), stride = 7))
        assertNull(saveScreenshotPng(width = 2, height = 2, rgba = ByteArray(8), stride = 8))
    }

    @Test
    fun screenshotClipboardFailureRemainsExplicit() {
        assertFalse(copyScreenshotPng(width = 2, height = 2, rgba = ByteArray(8), stride = 8))
    }
}
