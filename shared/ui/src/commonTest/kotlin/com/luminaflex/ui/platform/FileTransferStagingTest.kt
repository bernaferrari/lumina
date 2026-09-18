package com.luminaflex.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class FileTransferStagingTest {
    @Test
    fun sameNameTasksGetDifferentStagingDestinations() {
        val first = stagedTransferFileName("clipboard", FileTransferTaskId("task-a"), "photo.png")
        val second = stagedTransferFileName("clipboard", FileTransferTaskId("task-b"), "photo.png")

        assertNotEquals(first, second)
        assertEquals("lumina_clipboard_task-a_photo.png", first)
        assertEquals("lumina_clipboard_task-b_photo.png", second)
    }

    @Test
    fun taskDestinationSanitizesKindAndSourceName() {
        val name = stagedTransferFileName("drop images", FileTransferTaskId("task-1"), "../my photo.png")

        assertEquals("lumina_drop_images_task-1_my_photo.png", name)
    }
}
