package com.luminaflex.plugins

internal actual fun createDynamicLoader(signatureVerifier: PluginSignatureVerifier): PluginLoader = IosPluginLoader()

/** iOS loads only built-in plugins; dynamic JAR/WASM loading is desktop-only. */
class IosPluginLoader : PluginLoader {
    override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin {
        throw UnsupportedOperationException(
            "Dynamic plugin loading on iOS requires WASM runtime (install from desktop).",
        )
    }

    override suspend fun unload(pluginId: String) = Unit

    override fun loadedPlugins(): List<PluginMetadata> = emptyList()
}
