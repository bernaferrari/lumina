package com.luminaflex.engine.sunshine

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertNull

class SunshineScreenshotIosTest {
    @Test
    fun captureWithoutAnActiveNativeStreamFailsClosed() = runBlocking {
        val controller = SunshineStreamController()

        assertNull(controller.captureScreenshot())

        controller.close()
    }
}
