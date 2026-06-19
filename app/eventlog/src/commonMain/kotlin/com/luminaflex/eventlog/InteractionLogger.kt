package com.luminaflex.eventlog

import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.plugins.DefaultPluginEventBus
import com.luminaflex.plugins.PluginEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.time.Clock
import org.koin.core.annotation.Named
import org.koin.core.annotation.Singleton

@Singleton
class InteractionLogger(
    private val writer: JsonlEventLogWriter,
    private val configRepository: ConfigRepository,
    private val pluginEventBus: DefaultPluginEventBus,
    @Named("eventLog") private val scope: CoroutineScope,
) {
    private var sessionId: String? = null
    private var hostId: String? = null

    init {
        scope.launch {
            pluginEventBus.events.collectLatest { event ->
                when (event) {
                    is PluginEvent.SessionConnected -> {
                        setSessionContext(sessionId = event.sessionId, hostId = hostId)
                        recordLifecycle("session_connected", mapOf("session_id" to event.sessionId))
                    }
                    is PluginEvent.SessionDisconnected -> {
                        recordLifecycle("session_disconnected", mapOf("session_id" to event.sessionId))
                        clearSessionContext()
                    }
                    is PluginEvent.FrameCaptured -> {
                        // Skip per-frame noise — not useful for LLM training.
                    }
                    is PluginEvent.UserAction -> {
                        action(
                            surface = "plugin",
                            name = event.action,
                            attrs = mapOf("payload" to event.payload),
                        )
                    }
                }
            }
        }
    }

    fun logFilePath(): String = writer.logFilePath()

    fun setSessionContext(sessionId: String? = this.sessionId, hostId: String? = this.hostId) {
        this.sessionId = sessionId
        this.hostId = hostId
    }

    fun clearSessionContext() {
        sessionId = null
        hostId = null
    }

    fun enter(surface: String, attrs: Map<String, String> = emptyMap()) {
        record(InteractionKind.ENTER, surface = surface, attrs = attrs)
    }

    fun exit(surface: String, attrs: Map<String, String> = emptyMap()) {
        record(InteractionKind.EXIT, surface = surface, attrs = attrs)
    }

    fun action(surface: String, name: String, attrs: Map<String, String> = emptyMap()) {
        record(InteractionKind.ACTION, surface = surface, action = name, attrs = attrs)
    }

    fun state(surface: String, change: String, attrs: Map<String, String> = emptyMap()) {
        record(InteractionKind.STATE, surface = surface, action = change, attrs = attrs)
    }

    fun lifecycle(name: String, attrs: Map<String, String> = emptyMap()) {
        recordLifecycle(name, attrs)
    }

    private fun recordLifecycle(name: String, attrs: Map<String, String>) {
        record(
            kind = InteractionKind.LIFECYCLE,
            surface = "app",
            action = name,
            attrs = attrs,
        )
    }

    private fun record(
        kind: InteractionKind,
        surface: String,
        action: String? = null,
        attrs: Map<String, String> = emptyMap(),
    ) {
        scope.launch {
            val config = configRepository.getConfig()
            if (!config.features.developerMode || !config.security.auditLogging) return@launch
            val eventHostId = hostId ?: attrs["host_id"]
            writer.append(
                InteractionEvent(
                    ts = nowIso(),
                    kind = kind,
                    surface = surface,
                    action = action,
                    sessionId = sessionId,
                    hostId = eventHostId,
                    attrs = attrs,
                ),
            )
        }
    }

    private fun nowIso(): String = Clock.System.now().toString().replace(" ", "T")
}