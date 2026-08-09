package com.luminaflex.plugins

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.annotation.Singleton

@Singleton(binds = [PluginRegistry::class])
class DefaultPluginRegistry(
    private val loader: PluginLoader,
    private val builtins: BuiltinPluginLoader,
    private val signatureVerifier: PluginSignatureVerifier = DenyAllSignatureVerifier,
    private val permissionGrant: PluginPermissionGrant = InMemoryPluginPermissionGrant(),
) : PluginRegistry {
    // Mutated only from suspend entry points; every read/write is confined by [mutationMutex]
    // so concurrent installs/enables/uninstalls stay consistent. Mirrors the loadMutex pattern
    // in PersistentConfigRepository.
    private val installed = mutableMapOf<String, PluginMetadata>()
    private val enabled = mutableSetOf<String>()
    private val pluginState = MutableStateFlow<List<PluginMetadata>>(emptyList())
    private val mutationMutex = Mutex()

    override fun observePlugins(): Flow<List<PluginMetadata>> = pluginState.asStateFlow()

    /**
     * Install a dynamic (third-party) plugin bundle.
     *
     * Deny-by-default admission gate:
     *  1. The user must have explicitly confirmed installing this plugin id.
     *  2. Any sensitive capability ([SENSITIVE_PLUGIN_PERMISSIONS]) the plugin
     *     declares must ALSO be explicitly user-granted; declaration alone grants
     *     nothing.
     *  3. The bundle must pass signature verification (see [PluginSignatureVerifier])
     *     — unsigned/untrusted dynamic plugins are refused HERE, before the loader
     *     is ever asked to classload them. (The loader verifies again as defense
     *     in depth at the classload boundary.)
     *
     * Built-in plugins bypass this gate via [registerBuiltin].
     */
    override suspend fun install(id: String, source: ByteArray): Result<PluginMetadata> = runCatching {
        val metadata = parsePluginManifest(source)
        confirmDynamicInstall(id, metadata)
        val jarBytes = extractJarBytes(source)
        when (val signature = signatureVerifier.verify(metadata, jarBytes)) {
            is PluginSignatureResult.Untrusted -> throw PluginSecurityException(
                "Refused dynamic plugin '${metadata.id}': ${signature.reason}",
            )
            is PluginSignatureResult.Trusted -> Unit
        }
        loader.load(metadata, source)
        mutationMutex.withLock {
            installed[id] = metadata
            emit()
        }
        metadata
    }

    override suspend fun registerBuiltin(metadata: PluginMetadata): Result<PluginMetadata> = runCatching {
        mutationMutex.withLock {
            installed[metadata.id] = metadata
            builtins.load(metadata, byteArrayOf())
            emit()
        }
        metadata
    }

    override suspend fun uninstall(id: String): Result<Unit> = runCatching {
        mutationMutex.withLock {
            loader.unload(id)
            installed.remove(id)
            enabled.remove(id)
            permissionGrant.revoke(id)
            emit()
        }
    }

    override suspend fun enable(id: String): Result<Unit> = runCatching {
        mutationMutex.withLock {
            require(installed.containsKey(id)) { "Plugin not installed: $id" }
            enabled.add(id)
            emit()
        }
    }

    override suspend fun disable(id: String): Result<Unit> = runCatching {
        mutationMutex.withLock {
            enabled.remove(id)
            emit()
        }
    }

    private fun confirmDynamicInstall(id: String, metadata: PluginMetadata) {
        if (!permissionGrant.isInstallConfirmed(id)) {
            throw PluginSecurityException("Install of plugin '$id' requires explicit user confirmation")
        }
        val ungranted =
            metadata.permissions
                .filter { it in SENSITIVE_PLUGIN_PERMISSIONS && !permissionGrant.isPermissionGranted(id, it) }
        if (ungranted.isNotEmpty()) {
            throw PluginSecurityException(
                "Plugin '$id' declares sensitive capabilities $ungranted that were not user-granted",
            )
        }
    }

    private fun extractJarBytes(source: ByteArray): ByteArray {
        val separator = source.indexOf(0)
        require(separator in 0 until source.lastIndex) { "Plugin bundle must be manifest\\0jar-bytes" }
        return source.copyOfRange(separator + 1, source.size)
    }

    private fun emit() {
        pluginState.value = installed.values.filter { enabled.contains(it.id) }.toList()
    }
}

@Singleton
class BuiltinPluginLoader(private val eventBus: DefaultPluginEventBus) : PluginLoader {
    private val loaded = mutableMapOf<String, LuminaPlugin>()

    override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin {
        val plugin =
            instantiate(metadata.id)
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
