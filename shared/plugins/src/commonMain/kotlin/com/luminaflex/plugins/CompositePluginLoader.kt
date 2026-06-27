package com.luminaflex.plugins

import org.koin.core.annotation.Singleton

@Singleton(binds = [PluginLoader::class])
class CompositePluginLoader(
    private val builtins: BuiltinPluginLoader,
    signatureVerifier: PluginSignatureVerifier,
) : PluginLoader {
    private val dynamic = createDynamicLoader(signatureVerifier)

    override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin {
        builtins.instantiate(metadata.id)?.let { plugin ->
            return plugin
        }
        return dynamic.load(metadata, bytes)
    }

    override suspend fun unload(pluginId: String) {
        builtins.unload(pluginId)
        dynamic.unload(pluginId)
    }

    override fun loadedPlugins(): List<PluginMetadata> =
        (builtins.loadedPlugins() + dynamic.loadedPlugins()).distinctBy { it.id }
}

internal expect fun createDynamicLoader(signatureVerifier: PluginSignatureVerifier): PluginLoader
