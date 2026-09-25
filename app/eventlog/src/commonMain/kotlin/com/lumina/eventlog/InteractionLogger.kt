package com.lumina.eventlog

import com.lumina.domain.repository.ConfigRepository
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.plugins.PluginEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.koin.core.annotation.Named
import org.koin.core.annotation.Singleton
import kotlin.time.Clock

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

    private fun record(kind: InteractionKind, surface: String, action: String? = null, attrs: Map<String, String> = emptyMap()) {
        // Capture session context before launching: the launched coroutine runs after the
        // (suspending) config read, racing with setSessionContext()/clearSessionContext().
        val eventSessionId = sessionId
        val eventHostId = hostId ?: attrs["host_id"]
        scope.launch {
            val config = configRepository.getConfig()
            if (!config.features.developerMode || !config.security.auditLogging) return@launch
            writer.append(
                InteractionEvent(
                    ts = nowIso(),
                    kind = kind,
                    surface = surface,
                    action = action,
                    sessionId = eventSessionId,
                    hostId = eventHostId,
                    attrs = attrs,
                ),
            )
        }
    }

    private fun nowIso(): String = Clock.System
        .now()
        .toString()
        .replace(" ", "T")
}
