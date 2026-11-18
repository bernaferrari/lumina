package com.lumina.hostagent

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostAgentLauncherTest {
    @Test
    fun applicationSharingRequiresAnIndependentlyPairedDevice() {
        val arguments = HostAgentLauncher.buildArguments(HostAgentLauncher.Config())
        assertTrue("--require-pairing" in arguments)
        assertTrue("--device-password-file" !in arguments)
    }

    @Test
    fun hostAdmissionRangesAreForwardedToTheRustAgent() {
        val command = HostAgentLauncher.buildArguments(
            HostAgentLauncher.Config(
                allowCidrs = listOf("192.168.1.0/24", "10.0.0.0/8"),
            ),
        )

        val rangeFlags = command.indices
            .filter { command[it] == "--allow-cidr" }
            .map { command[it + 1] }
        assertEquals(listOf("192.168.1.0/24", "10.0.0.0/8"), rangeFlags)
    }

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

            if (!isWindows) {
                assertNull(HostAgentLauncher.statusBinaryPath())
                assertTrue(!File(userHome, ".lumina/bin/$fileName").exists())
            }
            val installed = HostAgentLauncher.binaryPath()
            assertEquals(installed, HostAgentLauncher.statusBinaryPath())

            assertEquals(File(userHome, ".lumina/bin/$fileName"), installed)
            assertContentEquals(expectedBytes, installed.readBytes())
            assertTrue(isWindows || installed.canExecute())
            val firstModified = installed.lastModified()
            val reused = HostAgentLauncher.binaryPath()
            assertEquals(installed, reused)
            assertEquals(firstModified, reused.lastModified())
            File(resources, fileName).writeText("updated-host-binary")
            assertEquals(installed, HostAgentLauncher.statusBinaryPath())
            assertContentEquals(expectedBytes, installed.readBytes())
            assertEquals("updated-host-binary", HostAgentLauncher.binaryPath().readText())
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
