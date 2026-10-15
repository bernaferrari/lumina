package com.lumina.ui.platform

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class ClipboardObserverRecoveryTest {
    @Test fun textChangesPreserveWhitespaceAndDeduplicateOnlyExactRepeats() = runTest {
        val stop = ClipboardContent.Text("end of controlled clipboard sequence")
        val samples = listOf(
            ClipboardContent.Text("x"),
            ClipboardContent.Text(" x "),
            ClipboardContent.Text(" x "),
            ClipboardContent.Text("x\n"),
            ClipboardContent.Text("\t \n"),
            stop,
        ).iterator()
        val changes = observeLocalClipboardChanges(intervalMs = 1) { samples.next() }
            .takeWhile { it != stop }
            .toList()

        assertEquals(
            listOf(
                ClipboardContent.Text("x"),
                ClipboardContent.Text(" x "),
                ClipboardContent.Text("x\n"),
                ClipboardContent.Text("\t \n"),
            ),
            changes,
            "A terminal or editor must receive the exact copied text, including indentation and line endings",
        )
    }

    @Test fun desktopPlatformReaderPreservesExactClipboardText() {
        for (text in listOf("  indented\n", "\t \n", "ação 😀\n")) {
            assertEquals(ClipboardContent.Text(text), readDesktopClipboardContent(java.awt.datatransfer.StringSelection(text)))
        }
    }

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
