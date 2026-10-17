package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionProfile
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax
import kotlin.concurrent.Volatile

/** The session's single Orbit host: every collaborator reduces its slice through it. */
internal typealias SessionHost = OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>

/** The receiver of a running session intent. */
internal typealias SessionSyntax = Syntax<SessionUiState, SessionSideEffect>

/**
 * Bookkeeping every session collaborator shares: the coroutine lanes, the
 * live engine, and the lifecycle flags that gate late work.
 *
 * All engine writes happen inside Orbit intents, which the event loop
 * serializes on Dispatchers.Default — the single-writer rule relies on that
 * confinement. [com.lumina.ui.viewmodel.SessionViewModel.close] is the one
 * out-of-intent entry point; its cleanup work is funneled through an intent
 * first.
 */
internal class SessionRuntime(parentScope: CoroutineScope, private val sessionRemoteIo: SessionRemoteIo) {
    val lifecycleJob = SupervisorJob(parentScope.coroutineContext[Job])
    val scope = CoroutineScope(parentScope.coroutineContext + lifecycleJob)

    /**
     * Native teardown lane on Default. Close cancels [lifecycleJob] once the
     * engine snapshot is captured but before engine/media teardown runs, so that
     * blocking work must live outside the cancelled tree.
     */
    val teardownScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Default)

    /**
     * The live protocol engine. Volatile: the idle-heartbeat collector also
     * reads it from Default threads to gate stale-generation stamps.
     */
    @Volatile
    var engine: ProtocolEngine? = null

    /** An engine whose disconnect is still running; a reused engine must wait for it. */
    var retiringEngine: Pair<ProtocolEngine, Job>? = null

    /** Cross-thread flag: set from Main during composition disposal, read by intents. */
    @Volatile
    var closed = false

    var lastProfile: ConnectionProfile? = null

    /** Preserved across reconnects so a companion session never silently becomes video. */
    var companionSession = false

    @Volatile
    var sessionBackgrounded = false

    suspend fun disposeProtocolEngine(owner: ProtocolEngine?) {
        if (owner == null) return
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
