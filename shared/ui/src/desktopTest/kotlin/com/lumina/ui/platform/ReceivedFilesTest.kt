package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_couldn_t_open_received_files
import com.lumina.ui.text.assertText
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReceivedFilesTest {
    @Test
    fun revealsOnlyTheResolvedDirectoryAndNeverChoosesAChildFile() {
        val directory = Files.createTempDirectory("lumina-received-folder-test")
        val opened = mutableListOf<File>()
        try {
            Files.writeString(directory.resolve("do-not-run.sh"), "untrusted contents")
            val result = revealConfiguredReceivedFiles({ directory.toString() }, { opened += it })
            assertTrue(result.isSuccess)
            assertEquals(listOf(directory.toFile()), opened)
        } finally {
            Files.deleteIfExists(directory.resolve("do-not-run.sh"))
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun missingOrFileDestinationNeverCallsTheOsOpener() {
        val directory = Files.createTempDirectory("lumina-received-folder-invalid")
        val file = directory.resolve("file.txt")
        val opened = mutableListOf<File>()
        try {
            Files.writeString(file, "contents")
            for (path in listOf(directory.resolve("missing"), file)) {
                val result = revealConfiguredReceivedFiles({ path.toString() }, { opened += it })
                assertTrue(result.isFailure)
                assertText(Res.string.pio_couldn_t_open_received_files, (result.exceptionOrNull() as? ReceivedFilesRevealFailure)?.text)
            }
            assertTrue(opened.isEmpty())
        } finally {
            Files.deleteIfExists(file)
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun directorySymlinkCannotRevealAReplacementTarget() {
        val directory = Files.createTempDirectory("lumina-received-folder-symlink")
        val target = Files.createTempDirectory("lumina-received-folder-foreign")
        val link = directory.resolve("incoming")
        val opened = mutableListOf<File>()
        try {
            val created = runCatching { Files.createSymbolicLink(link, target) }.isSuccess
            org.junit.Assume.assumeTrue("This OS account cannot create symlinks", created)
            val result = revealConfiguredReceivedFiles({ link.toString() }, { opened += it })
            assertTrue(result.isFailure)
            assertTrue(opened.isEmpty())
        } finally {
            Files.deleteIfExists(link)
            Files.deleteIfExists(directory)
            Files.deleteIfExists(target)
        }
    }

    @Test
    fun osOpenerFailureIsAReadableFailedOutcome() {
        val directory = Files.createTempDirectory("lumina-received-folder-opener")
        try {
            val result = revealConfiguredReceivedFiles({ directory.toString() }) { throw IOException("OS opener fixture") }
            assertFalse(result.isSuccess)
            assertText(Res.string.pio_couldn_t_open_received_files, (result.exceptionOrNull() as? ReceivedFilesRevealFailure)?.text)
            assertTrue(result.exceptionOrNull()?.cause is IOException)
        } finally {
            Files.deleteIfExists(directory)
        }
    }
}
