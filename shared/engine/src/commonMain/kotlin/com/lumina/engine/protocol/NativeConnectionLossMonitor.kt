package com.lumina.engine.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Watches native transport close state; retains terminal feedback until observation or explicit retirement. */
internal class NativeConnectionLossMonitor(
    private val generations: ConnectionGenerationGuard,
    private val readIsConnected: suspend () -> Boolean,
    private val onRetired: () -> Unit,
) {
    private val foreground = MutableStateFlow(true)
    private val terminalEvent = MutableStateFlow<ConnectionEvent?>(null)
    private var monitorJob: Job? = null

    val events: Flow<ConnectionEvent> = terminalEvent.filterNotNull()

    fun setAppForeground(isForeground: Boolean) {
        foreground.value = isForeground
    }

    /**
     * Poll on [scope], the connection's owned scope: cancelling it on disconnect
     * or retirement stops the worker, so no ad-hoc scope outlives its session.
     */
    fun start(generation: Long, scope: CoroutineScope): Job {
        stop()
        return scope.launch(Dispatchers.Default) {
            while (isActive && generations.isCurrent(generation)) {
                foreground.first { it }
                delay(POLL_INTERVAL_MS)
                if (!foreground.value || !generations.isCurrent(generation)) continue
                val connected = try {
                    readIsConnected()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    foreground.first { it }
                    currentCoroutineContext().ensureActive()
                    publishTerminal(generation, ConnectionEvent.UnrecoverableError(error))
                    return@launch
                }
                currentCoroutineContext().ensureActive()
                if (!foreground.value) continue
                if (!connected) {
                    publishTerminal(generation, ConnectionEvent.ConnectionLost)
                    return@launch
                }
            }
        }.also { monitorJob = it }
    }

    /** Caller retires its guard token before stopping, so a racing terminal callback cannot refill feedback. */
    fun stop() {
        monitorJob?.cancel()
        monitorJob = null
        terminalEvent.value = null
    }

    private fun publishTerminal(generation: Long, event: ConnectionEvent) {
        generations.retireIfCurrent(generation) {
            onRetired()
            terminalEvent.value = event
        }
    }

    private companion object {
        const val POLL_INTERVAL_MS = 250L
    }
}
