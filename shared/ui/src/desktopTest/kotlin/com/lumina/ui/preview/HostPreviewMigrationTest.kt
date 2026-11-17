package com.lumina.ui.preview

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.FileSystem
import okio.Path.Companion.toPath

class HostPreviewMigrationTest {
    @Test
    fun clearsOldPreviewFilesOnlyFromThePreviewDirectory() {
        val temporary = Files.createTempDirectory("lumina-preview-migration").toFile()
        try {
            val previews = temporary.resolve("previews").apply { mkdir() }
            val oldImage = previews.resolve("host_123.jpg").apply { writeText("old preview") }
            val otherFile = previews.resolve("notes.txt").apply { writeText("keep") }
            val otherImage = temporary.resolve("photos.jpg").apply { writeText("keep") }
            val folder = previews.resolve("folder.jpg").apply { mkdir() }

            removeLegacyPreviewFiles(FileSystem.SYSTEM, previews.absolutePath.toPath())

            assertFalse(oldImage.exists())
            assertTrue(otherFile.isFile)
            assertTrue(otherImage.isFile)
            assertTrue(folder.isDirectory)
        } finally {
            temporary.deleteRecursively()
        }
    }
}
