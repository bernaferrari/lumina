package com.lumina.ui.platform

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    @Test fun distinctImagesWithTheSameHashAreBothDelivered() = runTest {
        val first = ClipboardContent.Image(byteArrayOf(0, 31), "copy.png", "image/png")
        val second = ClipboardContent.Image(byteArrayOf(1, 0), "copy.png", "image/png")
        assertEquals(first.bytes.contentHashCode(), second.bytes.contentHashCode())
        val stop = ClipboardContent.Text("stop")
        val samples = listOf(first, second, stop).iterator()
        val changes = observeLocalClipboardChanges(intervalMs = 1) { samples.next() }
            .takeWhile { it != stop }.toList()
        assertEquals(listOf(first, second), changes)
    }

    @Test fun imageIdentityIncludesMimeTypeAndOwnsItsBytes() {
        val bytes = byteArrayOf(1, 2)
        val identity = ClipboardImageIdentity(bytes, "image/png")
        bytes[0] = 3
        assertTrue(identity.matches(byteArrayOf(1, 2), "image/png"))
        assertFalse(identity.matches(bytes, "image/png"))
        assertFalse(identity.matches(byteArrayOf(1, 2), "image/jpeg"))
    }

    @Test fun renamingAnImageIsNotANewCopyButChangingItsMimeTypeIs() = runTest {
        val image = ClipboardContent.Image(byteArrayOf(1, 2), "original.png", "image/png")
        val changedType = image.copy(mimeType = "image/jpeg")
        val stop = ClipboardContent.Text("stop")
        val samples = listOf(image, image.copy(fileName = "renamed.png"), changedType, stop).iterator()
        val changes = observeLocalClipboardChanges(intervalMs = 1) { samples.next() }
            .takeWhile { it != stop }.toList()
        assertEquals(listOf(image, changedType), changes)
    }
}
