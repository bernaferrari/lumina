package com.lumina.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class FileTransferStagingTest {
    @Test
    fun sameNameTasksGetDifferentStagingDestinations() {
        val first = stagedTransferDirectoryName("clipboard", FileTransferTaskId("task-a"))
        val second = stagedTransferDirectoryName("clipboard", FileTransferTaskId("task-b"))

        assertNotEquals(first, second)
        assertEquals("lumina_clipboard_task-a", first)
        assertEquals("lumina_clipboard_task-b", second)
    }

    @Test
    fun taskDirectorySanitizesKindAndLeafKeepsUserFilename() {
        val name = stagedTransferDirectoryName("drop images", FileTransferTaskId("task-1"))

        assertEquals("lumina_drop_images_task-1", name)
        assertEquals("my photo.png", transferFileLeaf("../my photo.png"))
    }
}
