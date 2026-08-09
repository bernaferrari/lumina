package com.luminaflex.plugins

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CapabilityPluginApiTest {
    @Test
    fun pluginWithNoPermissions_cannotUseFileNetworkOrInput() {
        runBlocking {
            val api = CapabilityPluginApi(RecordingPluginApi(), meta("p", permissions = emptyList()), InMemoryPluginPermissionGrant())

            assertFailsWith<PluginCapabilityException> { api.readFile("/etc/passwd") }
            assertFailsWith<PluginCapabilityException> { api.writeFile("/tmp/x", byteArrayOf()) }
            assertFailsWith<PluginCapabilityException> { api.fetchUri("https://evil.example") }
            assertFailsWith<PluginCapabilityException> { api.executeMacro(listOf(MacroStep("click", emptyMap()))) }
        }
    }

    @Test
    fun declaredButUngrantedSensitiveCapability_isBlocked() {
        runBlocking {
            // NETWORK declared in the manifest, but the user never granted it.
            val grant = InMemoryPluginPermissionGrant()
            val api =
                CapabilityPluginApi(
                    RecordingPluginApi(),
                    meta("p", permissions = listOf(PluginPermission.NETWORK)),
                    grant,
                )
            assertFailsWith<PluginCapabilityException> { api.fetchUri("https://x") }
        }
    }

    @Test
    fun undeclaredCapability_isBlockedEvenIfGranted() {
        runBlocking {
            // User grants NETWORK, but the manifest never declared it.
            val grant = InMemoryPluginPermissionGrant().apply { approve("p", setOf(PluginPermission.NETWORK)) }
            val api =
                CapabilityPluginApi(
                    RecordingPluginApi(),
                    meta("p", permissions = emptyList()),
                    grant,
                )
            assertFailsWith<PluginCapabilityException> { api.fetchUri("https://x") }
        }
    }

    @Test
    fun declaredAndGrantedSensitiveCapability_isAllowed() {
        runBlocking {
            val grant =
                InMemoryPluginPermissionGrant()
                    .apply { approve("p", setOf(PluginPermission.NETWORK, PluginPermission.FILE_ACCESS)) }
            val recorder = RecordingPluginApi()
            val api =
                CapabilityPluginApi(
                    recorder,
                    meta("p", permissions = listOf(PluginPermission.NETWORK, PluginPermission.FILE_ACCESS)),
                    grant,
                )

            assertEquals("ok", api.fetchUri("https://x"))
            assertTrue(api.readFile("/etc/hosts").isNotEmpty())
            assertTrue(listOf("https://x") == recorder.fetches)
            assertTrue(listOf("/etc/hosts") == recorder.reads)
        }
    }
}
