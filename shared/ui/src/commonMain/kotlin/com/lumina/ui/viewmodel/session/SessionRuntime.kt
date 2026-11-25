package com.lumina.ui.viewmodel.session

import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectionProfile
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.TeardownLane
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/** The session's single Orbit host: every collaborator reduces its slice through it. */
internal typealias SessionHost = OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>

/** The receiver of a running session intent. */
internal typealias SessionSyntax = Syntax<SessionUiState, SessionSideEffect>

/**
 * Bookkeeping every session collaborator shares: the coroutine lanes, the
 * live engine, and the lifecycle flags that gate late work.
 *
 * Orbit intents can overlap across suspension. Deferred work must keep the
 * connection generation and foreground lease it was admitted under.
 */
internal class SessionRuntime(parentScope: CoroutineScope, private val sessionRemoteIo: SessionRemoteIo) {
    val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)

    /**
     * Native teardown lane on Default. Close cancels [lifecycleJob] once the
     * engine snapshot is captured but before engine/media teardown runs, so that
     * blocking work must live outside the cancelled tree.
     */
    val teardownScope = TeardownLane(parentScope.coroutineContext[Job])

    class EngineLease(val engine: ProtocolEngine)

    private class EngineRetirement(val lease: EngineLease, val done: CompletableDeferred<Unit> = CompletableDeferred())

    private data class Lifecycle(
        val active: EngineLease? = null,
        val retiring: List<EngineRetirement> = emptyList(),
        val closed: Boolean = false,
        val foreground: Any? = Any(),
    )

    private val lifecycle = MutableStateFlow(Lifecycle())

    val engineLease: EngineLease? get() = lifecycle.value.active
    val engine: ProtocolEngine? get() = engineLease?.engine
    val closed: Boolean get() = lifecycle.value.closed

    var lastProfile: ConnectionProfile? = null

    /** Preserved across reconnects so a companion session never silently becomes video. */
    var companionSession = false

    var sessionBackgrounded: Boolean
        get() = lifecycle.value.foreground == null
        set(backgrounded) {
            lifecycle.update { current ->
                if (current.closed) {
                    current
                } else {
                    current.copy(foreground = if (backgrounded) null else current.foreground ?: Any())
                }
            }
        }

    fun foregroundLease(): Any? = lifecycle.value.foreground

    /** Reserve the exact engine instance before any connect or callback uses it. */
    suspend fun claimEngine(engine: ProtocolEngine, isCurrent: () -> Boolean): EngineLease? {
        val lease = EngineLease(engine)
        while (isCurrent()) {
            val current = lifecycle.value
            if (current.closed || !isCurrent()) return null
            val previous = current.active
            if (previous != null) {
                retireEngine(previous)
                continue
            }
            val draining = current.retiring.firstOrNull { it.lease.engine === engine }
            if (draining != null) {
                draining.done.await()
                continue
            }
            if (lifecycle.compareAndSet(current, current.copy(active = lease))) return lease
        }
        return null
    }

    fun ownsEngine(lease: EngineLease): Boolean = lifecycle.value.let { !it.closed && it.active === lease }

    /** A late cancellation can only dispose the lease it originally acquired. */
    fun retireEngine(lease: EngineLease?, stopAudio: Boolean = false): Job? {
        if (lease == null) return null
        val retirement = EngineRetirement(lease)
        while (true) {
            val current = lifecycle.value
            if (current.active !== lease) return current.retiring.firstOrNull { it.lease === lease }?.done
            val next = current.copy(active = null, retiring = current.retiring + retirement)
            if (lifecycle.compareAndSet(current, next)) break
        }
        teardownScope.launch {
            if (stopAudio) suspendRunCatching { lease.engine.stopAudio() }
            suspendRunCatching { disposeProtocolEngine(lease.engine) }
        }.invokeOnCompletion {
            lifecycle.update { it.copy(retiring = it.retiring - retirement) }
            retirement.done.complete(Unit)
        }
        return retirement.done
    }

    /** Stop admitting connections and foreground work before scheduling composition cleanup. */
    fun seal(): Boolean {
        while (true) {
            val current = lifecycle.value
            if (current.closed) return false
            if (lifecycle.compareAndSet(current, current.copy(closed = true, foreground = null))) return true
        }
    }

    private suspend fun disposeProtocolEngine(owner: ProtocolEngine) {
        try {
            sessionRemoteIo.retireEngine(owner)
        } finally {
            try {
                owner.disconnect()
            } finally {
                // A staged source can stay open until native transfer teardown completes.
                sessionRemoteIo.retireEngine(owner, retryPendingDeletes = true)
            }
        }
    }
}
