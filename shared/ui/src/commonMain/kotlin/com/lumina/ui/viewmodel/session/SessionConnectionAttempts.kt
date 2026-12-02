package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.ui.viewmodel.connectionErrorText
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.concurrent.Volatile

/**
 * Ownership tokens and the auto-reconnect budget shared by the connect flow
 * and the connection lifecycle. Immutable generation tokens distinguish
 * replacement/manual attempts while retaining one terminal outcome across
 * background/foreground notifications.
 */
internal class SessionConnectionAttempts(private val runtime: SessionRuntime) {
    data class AutomaticReconnectOwner(val generation: Long, val attempt: Int)

    class ConnectionAttemptOwner

    data class TerminalConnectionOutcome(val hostId: String, val engine: ProtocolEngine?, val message: String)

    enum class Prompt { VNC, RDP, CERTIFICATE }

    data class ConnectionAttemptState(
        val owner: ConnectionAttemptOwner,
        val terminalOutcome: TerminalConnectionOutcome? = null,
        val prompt: Prompt? = null,
    )

    val attemptState = MutableStateFlow(ConnectionAttemptState(ConnectionAttemptOwner()))

    /** 0-based count of auto-reconnect attempts used this session. */
    @Volatile
    var autoReconnectAttempts = 0

    /** Config snapshot used by the in-flight auto-reconnect decision chain. */
    @Volatile
    var lastAutoReconnectConfig: LuminaConfig? = null

    /**
     * Transient-failure copy that armed the in-flight chain. The post-delay
     * re-consult must see it, not the "Reconnecting…" status text that
     * the attempt writes into the UI state meanwhile — the status copy
     * carries no reconnectable keyword, so consulting it would silently SKIP
     * every retry.
     */
    @Volatile
    var lastAutoReconnectMessage: String? = null

    /** Pending auto-reconnect backoff coroutine; cancelled when the user takes over. */
    var autoReconnectJob: Job? = null

    @Volatile
    var automaticConnectOwner: AutomaticReconnectOwner? = null

    /**
     * Bumped by disconnect so an auto-reconnect chain whose completing intent
     * already sits in the serialized queue cannot resurrect the session.
     */
    @Volatile
    var reconnectGeneration = 0L

    /** Current Orbit connection intent, cancellable immediately by the user. */
    @Volatile
    var activeConnectJob: Job? = null

    /** A lifecycle event that arrived while backgrounded, replayed on foreground. */
    var deferredConnectionEvent: Pair<ProtocolEngine, ConnectionEvent>? = null

    val owner: ConnectionAttemptOwner get() = attemptState.value.owner

    fun retire(): ConnectionAttemptOwner = ConnectionAttemptOwner().also {
        attemptState.value = ConnectionAttemptState(it)
    }

    fun begin(expected: ConnectionAttemptOwner): ConnectionAttemptOwner? {
        val current = attemptState.value
        if (current.owner !== expected) return null
        val next = ConnectionAttemptState(ConnectionAttemptOwner())
        return next.owner.takeIf { attemptState.compareAndSet(current, next) }
    }

    fun offerPrompt(owner: ConnectionAttemptOwner, prompt: Prompt): Boolean {
        val current = attemptState.value
        return current.owner === owner && attemptState.compareAndSet(current, current.copy(prompt = prompt))
    }

    fun claimPrompt(prompt: Prompt): ConnectionAttemptOwner? {
        val current = attemptState.value
        if (current.prompt != prompt) return null
        return current.owner.takeIf { attemptState.compareAndSet(current, current.copy(prompt = null)) }
    }

    fun retainTerminalOutcome(owner: ConnectionAttemptOwner, hostId: String, engine: ProtocolEngine?, message: String): Boolean {
        val outcome = TerminalConnectionOutcome(hostId, engine, message)
        while (true) {
            val current = attemptState.value
            if (current.owner !== owner) return false
            if (attemptState.compareAndSet(current, current.copy(terminalOutcome = outcome))) return true
        }
    }

    /** Re-publishes a retained terminal failure if it still belongs to the live session. */
    suspend fun SessionSyntax.publishTerminalOutcome(): Boolean {
        val attempt = attemptState.value
        val outcome = attempt.terminalOutcome ?: return false
        if (runtime.closed ||
            state.connection.hostId != outcome.hostId ||
            runtime.engine !== outcome.engine ||
            state.connection.connectionStatus == ConnectionStatus.DISCONNECTED
        ) {
            return false
        }
        reduce {
            if (runtime.closed ||
                attemptState.value !== attempt ||
                state.connection.hostId != outcome.hostId ||
                runtime.engine !== outcome.engine ||
                state.connection.connectionStatus == ConnectionStatus.DISCONNECTED
            ) {
                state
            } else {
                state.copy(
                    connection = state.connection.copy(
                        connectionStatus = ConnectionStatus.ERROR,
                        errorMessage = connectionErrorText(outcome.message),
                    ),
                )
            }
        }
        return attemptState.value === attempt &&
            state.connection.connectionStatus == ConnectionStatus.ERROR &&
            state.connection.errorMessage == connectionErrorText(outcome.message)
    }

    fun automaticConnectAllowed(owner: AutomaticReconnectOwner?) =
        owner == null || (!runtime.sessionBackgrounded && owner.generation == reconnectGeneration)

    /** Whether [owner]'s attempt (and its automatic chain, if any) is still the one this session wants. */
    fun owns(owner: ConnectionAttemptOwner, automaticOwner: AutomaticReconnectOwner?) =
        !runtime.closed && automaticConnectAllowed(automaticOwner) && attemptState.value.owner === owner

    fun trackConnectJob(job: Job): Job {
        activeConnectJob = job
        job.invokeOnCompletion { if (activeConnectJob === job) activeConnectJob = null }
        return job
    }

    /** Forgets the automatic chain's owner and the failure that armed it. */
    fun clearAutomaticChain() {
        automaticConnectOwner = null
        lastAutoReconnectMessage = null
        lastAutoReconnectConfig = null
    }
}
