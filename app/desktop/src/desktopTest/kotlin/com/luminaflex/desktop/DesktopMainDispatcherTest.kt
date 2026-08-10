package com.luminaflex.desktop

import kotlinx.coroutines.Dispatchers
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test

class DesktopMainDispatcherTest {
    @Test
    fun mainDispatcherIsInstalled() {
        // Throws when the runtime classpath lacks a platform Main dispatcher.
        Dispatchers.Main.isDispatchNeeded(EmptyCoroutineContext)
    }
}
