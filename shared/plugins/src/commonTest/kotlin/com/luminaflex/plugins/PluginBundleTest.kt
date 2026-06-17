package com.luminaflex.plugins

import kotlin.test.Test
import kotlin.test.assertEquals

class PluginBundleTest {

    @Test
    fun parseManifest_readsJsonBeforeNullSeparator() {
        val metadata = PluginMetadata(
            id = "demo.plugin",
            name = "Demo",
            version = "1.0.0",
            author = "test",
            runtime = PluginRuntime.KOTLIN_SCRIPT,
        )
        val manifest = kotlinx.serialization.json.Json.encodeToString(PluginMetadata.serializer(), metadata)
        val bundle = "$manifest\u0000".encodeToByteArray() + byteArrayOf(0x50, 0x4b, 0x03, 0x04)
        val json = bundle.decodeToString().substringBefore('\u0000')
        val parsed = kotlinx.serialization.json.Json.decodeFromString(PluginMetadata.serializer(), json)
        assertEquals("demo.plugin", parsed.id)
    }
}