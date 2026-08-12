package com.luminaflex.hostagent

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HostAgentLauncherTest {
    @Test
    fun packagedBinaryIsInstalledIntoWritableRuntimeDirectory() {
        val temporaryRoot = createTempDirectory("lumina-host-launcher-test").toFile()
        val resources = File(temporaryRoot, "resources").apply { mkdirs() }
        val userHome = File(temporaryRoot, "home").apply { mkdirs() }
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val fileName = if (isWindows) "lumina-host-agent.exe" else "lumina-host-agent"
        val expectedBytes = "packaged-host-binary".encodeToByteArray()
        File(resources, fileName).apply {
            writeBytes(expectedBytes)
            if (!isWindows) setExecutable(false, false)
        }

        val previousResources = System.getProperty("compose.application.resources.dir")
        val previousHome = System.getProperty("user.home")
        try {
            System.setProperty("compose.application.resources.dir", resources.absolutePath)
            System.setProperty("user.home", userHome.absolutePath)

            val installed = HostAgentLauncher.binaryPath()

            assertEquals(File(userHome, ".luminaflex/bin/$fileName"), installed)
            assertContentEquals(expectedBytes, installed.readBytes())
            assertTrue(isWindows || installed.canExecute())
        } finally {
            previousResources?.let { System.setProperty("compose.application.resources.dir", it) }
                ?: System.clearProperty("compose.application.resources.dir")
            previousHome?.let { System.setProperty("user.home", it) }
                ?: System.clearProperty("user.home")
            temporaryRoot.deleteRecursively()
        }
    }
}
