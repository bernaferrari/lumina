package com.luminaflex.plugins

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

import org.koin.core.annotation.Singleton

@Singleton(binds = [PluginRegistry::class])
class DefaultPluginRegistry(
    private val loader: PluginLoader,
    private val builtins: BuiltinPluginLoader,
) : PluginRegistry {

    private val installed = mutableMapOf<String, PluginMetadata>()
    private val enabled = mutableSetOf<String>()
    private val _plugins = MutableStateFlow<List<PluginMetadata>>(emptyList())

    override fun observePlugins(): Flow<List<PluginMetadata>> = _plugins.asStateFlow()

    override suspend fun install(id: String, source: ByteArray): Result<PluginMetadata> = runCatching {
        val metadata = parsePluginManifest(source)
        installed[id] = metadata
        loader.load(metadata, source)
        emit()
        metadata
    }

    override suspend fun registerBuiltin(metadata: PluginMetadata): Result<PluginMetadata> = runCatching {
        installed[metadata.id] = metadata
        builtins.load(metadata, byteArrayOf())
        emit()
        metadata
    }

    override suspend fun uninstall(id: String): Result<Unit> = runCatching {
        loader.unload(id)
        installed.remove(id)
        enabled.remove(id)
        emit()
    }

    override suspend fun enable(id: String): Result<Unit> = runCatching {
        require(installed.containsKey(id)) { "Plugin not installed: $id" }
        enabled.add(id)
        emit()
    }

    override suspend fun disable(id: String): Result<Unit> = runCatching {
        enabled.remove(id)
        emit()
    }

    private fun emit() {
        _plugins.value = installed.values.filter { enabled.contains(it.id) }.toList()
    }

}

@Singleton
class BuiltinPluginLoader(
    private val eventBus: DefaultPluginEventBus,
) : PluginLoader {
    private val loaded = mutableMapOf<String, LuminaPlugin>()

    override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin {
        val plugin = instantiate(metadata.id)
            ?: throw IllegalArgumentException("Unknown built-in plugin ${metadata.id}")
        loaded[metadata.id] = plugin
        return plugin
    }

    override suspend fun unload(pluginId: String) {
        loaded.remove(pluginId)?.onUnload()
    }

    override fun loadedPlugins(): List<PluginMetadata> = loaded.values.map { it.metadata }

    fun instantiate(id: String): LuminaPlugin? = when (id) {
        "builtin.metrics" -> MetricsOverlayPlugin()
        "builtin.collaboration" -> CollaborationPlugin()
        "builtin.ai_assist" -> AiAssistPlugin(eventBus)
        "builtin.printing" -> PrintingPlugin(eventBus)
        else -> null
    }
}