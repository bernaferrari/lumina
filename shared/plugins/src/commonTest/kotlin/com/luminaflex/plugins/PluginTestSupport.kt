package com.luminaflex.plugins

import kotlinx.serialization.json.Json

/** Minimal metadata for tests; [PluginRuntime.NATIVE] is accepted by the JVM dynamic loader. */
fun meta(id: String, permissions: List<PluginPermission> = emptyList()): PluginMetadata = PluginMetadata(
    id = id,
    name = id,
    version = "1.0.0",
    author = "test",
    runtime = PluginRuntime.NATIVE,
    permissions = permissions,
)

fun manifestBundle(metadata: PluginMetadata, jarBytes: ByteArray): ByteArray {
    val manifest = Json.encodeToString(PluginMetadata.serializer(), metadata).encodeToByteArray()
    return manifest + byteArrayOf(0) + jarBytes
}

/** A [PluginApi] that records calls without performing any real host operation. */
class RecordingPluginApi : PluginApi {
    val overlays = mutableListOf<String>()
    val macros = mutableListOf<List<MacroStep>>()
    val reads = mutableListOf<String>()
    val writes = mutableListOf<Pair<String, ByteArray>>()
    val fetches = mutableListOf<String>()

    override suspend fun showOverlay(content: String) {
        overlays += content
    }

    override suspend fun runOcr(region: ScreenRegion): String = "ocr"

    override suspend fun summarizeScreen(): String = "summary"

    override suspend fun executeMacro(steps: List<MacroStep>) {
        macros += steps
    }

    override suspend fun readFile(path: String): ByteArray {
        reads += path
        return byteArrayOf(1)
    }

    override suspend fun writeFile(path: String, data: ByteArray) {
        writes += path to data
    }

    override suspend fun fetchUri(url: String): String {
        fetches += url
        return "ok"
    }
}

class FakePlugin(override val metadata: PluginMetadata) : LuminaPlugin {
    override suspend fun onLoad(context: PluginContext) {}

    override suspend fun onUnload() {}
}

/** Test [PluginLoader] that never performs signature verification; used to isolate registry logic. */
class FakePluginLoader : PluginLoader {
    val loaded = mutableSetOf<String>()

    override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin {
        loaded += metadata.id
        return FakePlugin(metadata)
    }

    override suspend fun unload(pluginId: String) {
        loaded -= pluginId
    }

    override fun loadedPlugins(): List<PluginMetadata> = emptyList()
}

/** Test-only verifier that trusts everything; lets registry tests focus on admission logic. */
object AlwaysTrustedVerifier : PluginSignatureVerifier {
    override fun verify(metadata: PluginMetadata, jarBytes: ByteArray): PluginSignatureResult = PluginSignatureResult.Trusted
}
