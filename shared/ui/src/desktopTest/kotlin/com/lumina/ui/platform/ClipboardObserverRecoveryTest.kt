package com.lumina.ui.platform

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ClipboardObserverRecoveryTest {
    @Test fun transientReadFailureDoesNotTerminateSynchronization() = runTest {
        var reads = 0
        val result = observeLocalClipboardChanges(intervalMs = 1) {
            if (++reads == 1) throw java.io.IOException("clipboard temporarily unavailable")
            ClipboardContent.Text("next content")
        }.first()
        assertEquals(ClipboardContent.Text("next content"), result)
        assertEquals(2, reads)
    }
}
