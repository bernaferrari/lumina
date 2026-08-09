package com.luminaflex.plugins

import kotlinx.serialization.Serializable

/**
 * Extensible plugin system — Kotlin scripting, WASM, and Rust dynamic libs.
 *
 * SECURITY MODEL: plugins do NOT run in a sandbox. Dynamic (third-party)
 * plugins are gated by signature verification at load time and a
 * capability-checked [PluginApi] facade at runtime (see [PluginTrust] and
 * [CapabilityPluginApi]). Genuine isolation of untrusted code requires an
 * out-of-process or WASM loader ([ProcessPluginLoader] / [WasmPluginLoader]);
 * in-process hardening only controls admission and host-API access.
 */
interface LuminaPlugin {
    val metadata: PluginMetadata

    suspend fun onLoad(context: PluginContext)

    suspend fun onUnload()
}

@Serializable
data class PluginMetadata(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val description: String = "",
    val runtime: PluginRuntime,
    val permissions: List<PluginPermission> = emptyList(),
    val minAppVersion: String = "0.1.0",
)

@Serializable
enum class PluginRuntime {
    KOTLIN_SCRIPT,

    /** Reserved — no loader yet. */
    WASM,

    /** Reserved — no loader yet. */
    RUST_DYLIB,
    NATIVE,
}

@Serializable
enum class PluginPermission {
    SCREEN_READ,
    SCREEN_WRITE,
    INPUT_INJECT,
    FILE_ACCESS,
    NETWORK,
    CLIPBOARD,
    AUDIO,
    AI_MODEL,
    UI_OVERLAY,
}

data class PluginContext(val config: Map<String, String>, val eventBus: PluginEventBus, val api: PluginApi)

interface PluginEventBus {
    suspend fun emit(event: PluginEvent)

    fun subscribe(handler: suspend (PluginEvent) -> Unit)
}

sealed interface PluginEvent {
    data class SessionConnected(val sessionId: String) : PluginEvent

    data class SessionDisconnected(val sessionId: String) : PluginEvent

    data class FrameCaptured(val width: Int, val height: Int) : PluginEvent

    data class UserAction(val action: String, val payload: String) : PluginEvent
}

interface PluginApi {
    suspend fun showOverlay(content: String)

    suspend fun runOcr(region: ScreenRegion): String

    suspend fun summarizeScreen(): String

    /** Inject a sequence of input events. Requires [PluginPermission.INPUT_INJECT]. */
    suspend fun executeMacro(steps: List<MacroStep>)

    /** Read a file from the host. Requires [PluginPermission.FILE_ACCESS]. */
    suspend fun readFile(path: String): ByteArray

    /** Write a file on the host. Requires [PluginPermission.FILE_ACCESS]. */
    suspend fun writeFile(path: String, data: ByteArray)

    /** Perform an HTTP(S) request. Requires [PluginPermission.NETWORK]. */
    suspend fun fetchUri(url: String): String
}

data class ScreenRegion(val x: Int, val y: Int, val width: Int, val height: Int)

data class MacroStep(val type: String, val params: Map<String, String>)

interface PluginLoader {
    suspend fun load(metadata: PluginMetadata, bytes: ByteArray): LuminaPlugin

    suspend fun unload(pluginId: String)

    fun loadedPlugins(): List<PluginMetadata>
}

interface PluginRegistry {
    suspend fun install(id: String, source: ByteArray): Result<PluginMetadata>

    suspend fun registerBuiltin(metadata: PluginMetadata): Result<PluginMetadata>

    suspend fun uninstall(id: String): Result<Unit>

    suspend fun enable(id: String): Result<Unit>

    suspend fun disable(id: String): Result<Unit>

    fun observePlugins(): kotlinx.coroutines.flow.Flow<List<PluginMetadata>>
}
