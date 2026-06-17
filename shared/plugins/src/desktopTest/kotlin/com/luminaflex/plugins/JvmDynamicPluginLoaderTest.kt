package com.luminaflex.plugins

import kotlin.test.Test
import kotlin.test.assertFailsWith

class JvmDynamicPluginLoaderTest {

    @Test
    fun rejectsBlockedPermissions() {
        val loader = JvmDynamicPluginLoader()
        val metadata = PluginMetadata(
            id = "unsafe.plugin",
            name = "Unsafe",
            version = "1.0.0",
            author = "test",
            runtime = PluginRuntime.NATIVE,
            permissions = listOf(PluginPermission.NETWORK),
        )
        val bundle = "{}".encodeToByteArray() + byteArrayOf(0) + byteArrayOf(1, 2, 3)
        assertFailsWith<SecurityException> {
            kotlinx.coroutines.runBlocking {
                loader.load(metadata, bundle)
            }
        }
    }
}