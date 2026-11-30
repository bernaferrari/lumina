package com.lumina.desktop

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopPrivateWriteTest {
    @Test
    fun privateWriteReplacesAtomicallyWithOwnerOnlyPermissionsAndNoTemporaryFiles() {
        val directory = Files.createTempDirectory("lumina-private-write").toFile()
        try {
            val target = java.io.File(directory, "relay-token")
            target.writeText("old-value")

            writePrivateTextAtomic(target, "new-value")

            assertEquals("new-value", target.readText())
            if (target.toPath().fileSystem.supportedFileAttributeViews().contains("posix")) {
                assertEquals(
                    "rw-------",
                    PosixFilePermissions.toString(Files.getPosixFilePermissions(target.toPath())),
                )
            }
            assertTrue(directory.list().orEmpty().none { it.endsWith(".tmp") })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun privateWriteRefusesSymlinkWithoutModifyingItsTarget() {
        val directory = Files.createTempDirectory("lumina-private-write-link").toFile()
        try {
            val protectedFile = java.io.File(directory, "protected")
            protectedFile.writeText("must-not-change")
            val link = java.io.File(directory, "relay-token")
            Files.createSymbolicLink(link.toPath(), protectedFile.toPath())

            assertFailsWith<IllegalStateException> {
                writePrivateTextAtomic(link, "attacker-controlled")
            }

            assertEquals("must-not-change", protectedFile.readText())
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertTrue(directory.list().orEmpty().none { it.endsWith(".tmp") })
        } finally {
            directory.deleteRecursively()
        }
    }
}
