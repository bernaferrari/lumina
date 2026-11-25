package com.lumina.plugins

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

@Singleton
class SessionPluginCoordinator(private val eventBus: DefaultPluginEventBus) {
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
}
