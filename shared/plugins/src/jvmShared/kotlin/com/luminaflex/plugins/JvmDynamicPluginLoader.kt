package com.luminaflex.plugins

import java.io.File
import java.net.URL
import java.net.URLClassLoader
import java.util.ServiceLoader

/**
 * Loads dynamically-installed JVM plugin bundles (JAR) via [ServiceLoader].
 *
 * Bundle format: UTF-8 JSON manifest, NUL separator, then JAR bytes.
 *
 * SECURITY: this loader is the in-process admission gate. Before ANY bytecode
 * is classloaded, the JAR MUST pass [PluginSignatureVerifier] — unsigned or
 * untrusted bundles are refused. Note that in-process classloading is **not** a
 * sandbox (see [PluginSignatureVerifier]); a signed, trusted plugin still runs
 * with host privileges once admitted. Sensitive capability enforcement at the
 * host-API level is handled by [CapabilityPluginApi] and [DefaultPluginRegistry].
 *
 * @param verifier mandatory signature gate; defaults to [DenyAllSignatureVerifier]
 *                 so a misconfigured loader refuses everything rather than
 *                 executing untrusted code.
 */
class JvmDynamicPluginLoader(
    private val verifier: PluginSignatureVerifier = DenyAllSignatureVerifier,
) : PluginLoader {
    private val loaded = mutableMapOf<String, LoadedPlugin>()

    override suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin {
        require(metadata.runtime == PluginRuntime.KOTLIN_SCRIPT || metadata.runtime == PluginRuntime.NATIVE) {
            "JVM loader supports KOTLIN_SCRIPT and NATIVE runtimes only"
        }

        val jarBytes = extractJarBytes(bytes)

        // ADMISSION GATE — refuse unsigned/untrusted bundles before classloading.
        when (val result = verifier.verify(metadata, jarBytes)) {
            is PluginSignatureResult.Trusted -> Unit
            is PluginSignatureResult.Untrusted -> throw SecurityException(
                "Refused dynamic plugin '${metadata.id}': ${result.reason}",
            )
        }

        val jarFile = writeTempJar(metadata.id, jarBytes)
        val parent = LuminaPlugin::class.java.classLoader
        val loader = URLClassLoader(arrayOf<URL>(jarFile.toURI().toURL()), parent)
        val plugin = ServiceLoader.load(LuminaPlugin::class.java, loader).firstOrNull()
            ?: throw IllegalStateException("Plugin JAR missing ${LuminaPlugin::class.java.name} service provider")

        loaded[metadata.id] = LoadedPlugin(plugin, loader, jarFile)
        return plugin
    }

    override suspend fun unload(pluginId: String) {
        val entry = loaded.remove(pluginId) ?: return
        entry.plugin.onUnload()
        entry.loader.close()
        entry.jarFile.delete()
    }

    override fun loadedPlugins(): List<PluginMetadata> =
        loaded.values.map { it.plugin.metadata }

    private fun extractJarBytes(bytes: ByteArray): ByteArray {
        require(bytes.size <= MAX_PLUGIN_BUNDLE_BYTES) {
            "Plugin bundle exceeds ${MAX_PLUGIN_BUNDLE_BYTES} byte limit"
        }
        val separator = bytes.indexOf(0)
        require(separator >= 0 && separator < bytes.lastIndex) {
            "Plugin bundle must be manifest\\0jar-bytes"
        }
        val jarBytes = bytes.copyOfRange(separator + 1, bytes.size)
        require(jarBytes.size <= MAX_PLUGIN_JAR_BYTES) {
            "Plugin JAR exceeds ${MAX_PLUGIN_JAR_BYTES} byte limit"
        }
        return jarBytes
    }

    private fun writeTempJar(pluginId: String, jarBytes: ByteArray): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "luminaflex-plugins").apply { mkdirs() }
        val jar = File(dir, "$pluginId-${System.currentTimeMillis()}.jar")
        jar.writeBytes(jarBytes)
        return jar
    }

    private data class LoadedPlugin(
        val plugin: LuminaPlugin,
        val loader: URLClassLoader,
        val jarFile: File,
    )

    companion object {
        private const val MAX_PLUGIN_JAR_BYTES = 32 * 1024 * 1024
        private const val MAX_PLUGIN_BUNDLE_BYTES = MAX_PLUGIN_JAR_BYTES + 64 * 1024
    }
}
