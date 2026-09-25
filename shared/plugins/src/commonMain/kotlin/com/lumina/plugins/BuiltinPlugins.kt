package com.lumina.plugins

import com.lumina.domain.model.LuminaConfig
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.koin.core.annotation.Singleton

@Singleton
class DefaultPluginEventBus : PluginEventBus {
    private val _events = MutableSharedFlow<PluginEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<PluginEvent> = _events.asSharedFlow()
    val hasSubscribers: Boolean get() = _events.subscriptionCount.value > 0

    override suspend fun emit(event: PluginEvent) {
        _events.emit(event)
    }

    override fun subscribe(handler: suspend (PluginEvent) -> Unit) {
        // Handled by SessionPluginCoordinator via events flow
    }

    suspend fun publish(event: PluginEvent) = emit(event)
}

class MetricsOverlayPlugin : LuminaPlugin {
    override val metadata =
        PluginMetadata(
            id = "builtin.metrics",
            name = "Session Metrics",
            version = "1.0.0",
            author = "Lumina",
            description = "Logs session lifecycle and frame events",
            runtime = PluginRuntime.KOTLIN_SCRIPT,
            permissions = listOf(PluginPermission.SCREEN_READ),
        )

    override suspend fun onLoad(context: PluginContext) {}

    override suspend fun onUnload() {}
}

class CollaborationPlugin : LuminaPlugin {
    override val metadata =
        PluginMetadata(
            id = "builtin.collaboration",
            name = "Collaboration",
            version = "1.0.0",
            author = "Lumina",
            description = "Tracks collaborator presence for shared sessions",
            runtime = PluginRuntime.KOTLIN_SCRIPT,
            permissions = listOf(PluginPermission.UI_OVERLAY),
        )

    override suspend fun onLoad(context: PluginContext) {}

    override suspend fun onUnload() {}
}

class AiAssistPlugin(private val eventBus: DefaultPluginEventBus) : LuminaPlugin {
    override val metadata =
        PluginMetadata(
            id = "builtin.ai_assist",
            name = "AI Assist",
            version = "0.1.0",
            author = "Lumina",
            description = "Session-aware assist hooks (clipboard hints, connection tips)",
            runtime = PluginRuntime.KOTLIN_SCRIPT,
            permissions = listOf(PluginPermission.UI_OVERLAY),
        )

    override suspend fun onLoad(context: PluginContext) = Unit

    override suspend fun onUnload() {}
}

class PrintingPlugin(private val eventBus: DefaultPluginEventBus) : LuminaPlugin {
    override val metadata =
        PluginMetadata(
            id = "builtin.printing",
            name = "Remote Printing",
            version = "0.1.0",
            author = "Lumina",
            description = "Negotiates printing capability for supported hosts",
            runtime = PluginRuntime.KOTLIN_SCRIPT,
            permissions = listOf(PluginPermission.FILE_ACCESS),
        )

    override suspend fun onLoad(context: PluginContext) = Unit

    override suspend fun onUnload() {}
}

object BuiltinPluginCatalog {
    val all: List<PluginMetadata> =
        listOf(
            MetricsOverlayPlugin().metadata,
            CollaborationPlugin().metadata,
            aiAssistMetadata(),
            printingMetadata(),
        )

    fun aiAssistMetadata(): PluginMetadata = PluginMetadata(
        id = "builtin.ai_assist",
        name = "AI Assist",
        version = "0.1.0",
        author = "Lumina",
        description = "Session-aware assist hooks (clipboard hints, connection tips)",
        runtime = PluginRuntime.KOTLIN_SCRIPT,
        permissions = listOf(PluginPermission.UI_OVERLAY),
    )

    fun printingMetadata(): PluginMetadata = PluginMetadata(
        id = "builtin.printing",
        name = "Remote Printing",
        version = "0.1.0",
        author = "Lumina",
        description = "Negotiates printing capability for supported hosts",
        runtime = PluginRuntime.KOTLIN_SCRIPT,
        permissions = listOf(PluginPermission.FILE_ACCESS),
    )
}

@Singleton
class SessionPluginCoordinator(private val registry: PluginRegistry, private val eventBus: DefaultPluginEventBus) {
    suspend fun onSessionConnected(sessionId: String) {
        eventBus.publish(PluginEvent.SessionConnected(sessionId))
    }

    suspend fun onSessionDisconnected(sessionId: String) {
        eventBus.publish(PluginEvent.SessionDisconnected(sessionId))
    }

    suspend fun onFrameCaptured(width: Int, height: Int) {
        // Frame-captured is the only per-frame event; with no plugin attached
        // (the common case) publishing would allocate an event per frame for
        // nothing. The remaining lifecycle events are rare and stay unconditional.
        if (!eventBus.hasSubscribers) return
        eventBus.publish(PluginEvent.FrameCaptured(width, height))
    }

    suspend fun ensureBuiltins(config: LuminaConfig? = null) {
        BuiltinPluginCatalog.all.forEach { metadata ->
            val enabledByDefault =
                when (metadata.id) {
                    "builtin.metrics" -> config?.features?.developerMode == true
                    "builtin.ai_assist" -> config?.features?.aiAssist == true
                    "builtin.printing" -> config?.features?.printing == true
                    "builtin.collaboration" -> config?.features?.collaboration == true
                    else -> false
                }
            registry.registerBuiltin(metadata).onSuccess {
                if (enabledByDefault) registry.enable(metadata.id)
            }
        }
    }
}
