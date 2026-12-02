package com.lumina.ui.viewmodel.session

import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_conn_interrupted_check
import com.lumina.ui.res.msg_couldn_t_reconnect_after_tries
import com.lumina.ui.res.msg_couldn_t_reconnect_after_tries_tap_retry
import com.lumina.ui.res.msg_session_exported_to
import com.lumina.ui.res.msg_session_saved_to
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.ConnectionErrorMessages
import com.lumina.ui.viewmodel.SessionEngineObserver
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.classifyConnectionError
import com.lumina.ui.viewmodel.connectionErrorText
import com.lumina.ui.viewmodel.interruptFileTransfers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile

/**
 * Everything that happens to a session after it was first opened: engine
 * lifecycle events, the auto-reconnect chain, explicit retry/disconnect, app
 * background/foreground, and composition-lifecycle close.
 */
internal class SessionConnectionLifecycle(
    private val host: SessionHost,
    private val runtime: SessionRuntime,
    private val attempts: SessionConnectionAttempts,
    private val connectFlow: () -> SessionConnectFlow,
    private val configRepository: ConfigRepository,
    private val interactionLogger: InteractionLogger,
    private val sessionMedia: SessionMediaServices,
    private val sessionInput: SessionInputActions,
    private val channels: SessionStreamChannels,
    private val videoHealth: SessionVideoHealthWatch,
    private val adaptiveQuality: SessionAdaptiveQuality,
    private val performanceComparison: StreamPerformanceComparison,
    private val sunshine: () -> SunshineSessionOrchestrator,
    private val engineObserver: () -> SessionEngineObserver,
    private val releaseHeldInput: suspend () -> Unit,
) {
    @Volatile
    private var foregroundResuming = false

    @Volatile
    private var visibilityGeneration = 0L

    private var backgroundCleanupJob: Job? = null

    /** Engine-reported mid-session lifecycle events (reconnects, unrecoverable loss). */
    fun onEngineConnectionEvent(owner: ProtocolEngine, event: ConnectionEvent) {
        fun ownsEvent() = !runtime.closed &&
            runtime.engine === owner &&
            host.container.stateFlow.value.connection.connectionStatus != ConnectionStatus.DISCONNECTED
        if (!ownsEvent()) return
        when (event) {
            ConnectionEvent.Reconnected -> host.intent {
                if (!ownsEvent() || !owner.isConnected) return@intent
                if (runtime.sessionBackgrounded) {
                    attempts.deferredConnectionEvent = owner to event
                    return@intent
                }
                attempts.autoReconnectJob?.cancel()
                attempts.autoReconnectJob = null
                attempts.reconnectGeneration++
                attempts.automaticConnectOwner = null
                attempts.autoReconnectAttempts = 0
                attempts.lastAutoReconnectMessage = null
                attempts.lastAutoReconnectConfig = null
                videoHealth.reset(armNow = true)
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            connectionStatus = ConnectionStatus.CONNECTED,
                            errorMessage = null,
                        ),
                        input = state.input.copy(
                            reverseScroll = if (owner.scrollDirectionHandledByHost) false else state.input.reverseScroll,
                        ),
                    )
                }
            }

            ConnectionEvent.ConnectionLost -> host.intent {
                if (!ownsEvent()) return@intent
                if (runtime.sessionBackgrounded) {
                    attempts.deferredConnectionEvent = owner to event
                    return@intent
                }
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            connectionStatus = ConnectionStatus.RECONNECTING,
                            errorMessage = uiText(Res.string.msg_conn_interrupted_check),
                        ),
                        transfers = state.transfers.copy(
                            fileTransfers = interruptFileTransfers(state.transfers.fileTransfers),
                        ),
                    )
                }
                scheduleAutoReconnect(ConnectionErrorMessages.INTERRUPTED)
            }

            is ConnectionEvent.Reconnecting -> host.intent {
                if (!ownsEvent()) return@intent
                if (runtime.sessionBackgrounded) {
                    attempts.deferredConnectionEvent = owner to event
                    return@intent
                }
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            connectionStatus = ConnectionStatus.RECONNECTING,
                            errorMessage = SessionLifecyclePolicy.reconnectingStatusMessage(
                                event.attempt - 1,
                                SessionLifecyclePolicy.nextReconnectDelayMs(event.attempt - 1) ?: 0L,
                            ),
                        ),
                        transfers = state.transfers.copy(
                            fileTransfers = interruptFileTransfers(state.transfers.fileTransfers),
                        ),
                    )
                }
            }

            is ConnectionEvent.UnrecoverableError -> host.intent {
                if (!ownsEvent()) return@intent
                attempts.autoReconnectJob?.cancel()
                attempts.autoReconnectJob = null
                attempts.reconnectGeneration++
                attempts.clearAutomaticChain()
                if (runtime.sessionBackgrounded) {
                    attempts.deferredConnectionEvent = owner to event
                    return@intent
                }
                val message = classifyConnectionError(event.cause, owner.transport)
                interactionLogger.state(
                    "screen.session",
                    "connection_status",
                    mapOf("status" to ConnectionStatus.ERROR.name, "error" to message),
                )
                reduce {
                    state.copy(
                        connection = state.connection.copy(
                            connectionStatus = ConnectionStatus.ERROR,
                            errorMessage = connectionErrorText(message),
                        ),
                        transfers = state.transfers.copy(
                            fileTransfers = interruptFileTransfers(state.transfers.fileTransfers),
                        ),
                    )
                }
                postSideEffect(SessionSideEffect.ShowToast(connectionErrorText(message)))
            }
        }
    }

    fun scheduleAutoReconnect(message: String, resumeImmediately: Boolean = false) {
        if (attempts.attemptState.value.terminalOutcome != null) return
        // Cancel-and-replace: a second transient failure while a chain waits
        // restarts one backoff instead of racing two chains.
        attempts.autoReconnectJob?.cancel()
        attempts.lastAutoReconnectMessage = message
        if (runtime.closed || runtime.sessionBackgrounded) return
        // Cancelling a coroutine cannot recall an already queued Orbit intent.
        // Every replacement chain therefore gets its own admission generation.
        val generation = ++attempts.reconnectGeneration
        fun superseded() = runtime.closed || runtime.sessionBackgrounded || attempts.reconnectGeneration != generation
        attempts.autoReconnectJob =
            runtime.scope.launch {
                if (runtime.closed || runtime.sessionBackgrounded) return@launch
                val config = configRepository.getConfig()
                if (superseded()) return@launch
                val attempt = attempts.autoReconnectAttempts
                attempts.lastAutoReconnectConfig = config
                attempts.lastAutoReconnectMessage = message
                // Pre-delay consult: config/transient gate + attempt-budget exhaustion.
                when (
                    SessionLifecyclePolicy.autoReconnectDecision(
                        attemptIndex = attempt,
                        config = config,
                        message = message,
                        currentStatus = ConnectionStatus.RECONNECTING,
                    )
                ) {
                    AutoReconnectDecision.SKIP -> {
                        host.intent {
                            if (superseded()) return@intent
                            if (state.connection.connectionStatus != ConnectionStatus.RECONNECTING) return@intent
                            reduce {
                                if (superseded() || state.connection.connectionStatus != ConnectionStatus.RECONNECTING) {
                                    state
                                } else {
                                    state.copy(
                                        connection = state.connection.copy(
                                            connectionStatus = ConnectionStatus.ERROR,
                                            errorMessage = state.connection.errorMessage ?: connectionErrorText(message),
                                        ),
                                    )
                                }
                            }
                        }
                        return@launch
                    }
                    AutoReconnectDecision.EXHAUSTED -> {
                        host.intent {
                            if (superseded()) return@intent
                            reduce {
                                state.copy(
                                    connection = state.connection.copy(
                                        connectionStatus = ConnectionStatus.ERROR,
                                        errorMessage = exhaustedReconnectMessage(),
                                    ),
                                )
                            }
                            postSideEffect(
                                SessionSideEffect.ShowToast(
                                    uiText(
                                        Res.string.msg_couldn_t_reconnect_after_tries,
                                        SessionLifecyclePolicy.MAX_AUTO_RECONNECT_ATTEMPTS,
                                    ),
                                ),
                            )
                        }
                        return@launch
                    }
                    AutoReconnectDecision.WAIT -> Unit
                }
                val delayMs = if (resumeImmediately) 0L else SessionLifecyclePolicy.nextReconnectDelayMs(attempt) ?: return@launch
                host.intent {
                    if (superseded()) return@intent
                    beginAutoReconnectAttempt(attempt, delayMs, generation)
                }.join()
                if (superseded()) return@launch
                delay(delayMs)
                if (superseded()) return@launch
                if (attempts.autoReconnectJob === currentCoroutineContext()[Job]) attempts.autoReconnectJob = null
                completeAutoReconnect(attempt, generation)
            }
    }

    private fun exhaustedReconnectMessage(): UiText =
        uiText(Res.string.msg_couldn_t_reconnect_after_tries_tap_retry, SessionLifecyclePolicy.MAX_AUTO_RECONNECT_ATTEMPTS)

    private suspend fun SessionSyntax.beginAutoReconnectAttempt(attempt: Int, delayMs: Long, generation: Long) {
        adaptiveQuality.stop()
        channels.retireStream()
        // The old stream's frame clock is meaningless for the attempt ahead.
        videoHealth.reset(armNow = false)
        if (runtime.closed || runtime.sessionBackgrounded || attempts.reconnectGeneration != generation) return
        reduce {
            state.copy(
                connection = state.connection.copy(
                    connectionStatus = ConnectionStatus.RECONNECTING,
                    errorMessage = SessionLifecyclePolicy.reconnectingStatusMessage(attempt, delayMs),
                ),
            )
        }
    }

    /**
     * The post-delay half of the auto-reconnect chain, collapsed into ONE intent:
     * every input is re-read inside the intent, so a disconnect()/close() that
     * landed during the backoff — or while this intent sat queued behind it —
     * shows up as the reconnect generation having moved or the live status having
     * left RECONNECTING, and aborts instead of resurrecting the session.
     */
    private fun completeAutoReconnect(attempt: Int, generation: Long) = host.intent {
        if (runtime.closed || runtime.sessionBackgrounded || attempts.attemptState.value.terminalOutcome != null) return@intent
        if (attempts.reconnectGeneration != generation) return@intent
        if (attempts.autoReconnectAttempts != attempt) return@intent
        val profile = runtime.lastProfile ?: return@intent
        // Post-delay consult of the same policy decision point: the user-cancel
        // bail (status left RECONNECTING) can only be evaluated once the wait
        // has elapsed, so re-consult with the live state read here.
        if (SessionLifecyclePolicy.autoReconnectDecision(
                attemptIndex = attempt,
                config = attempts.lastAutoReconnectConfig ?: return@intent,
                // The chain always records the failure that armed it; the published copy is UI text, not policy input.
                message = attempts.lastAutoReconnectMessage.orEmpty(),
                currentStatus = state.connection.connectionStatus,
            ) == AutoReconnectDecision.SKIP
        ) {
            attempts.autoReconnectAttempts = 0
            return@intent
        }
        engineObserver().stopObserving()
        channels.publishRemoteCursor(null)
        runtime.retireEngine(runtime.engineLease)
        retireMediaForEngineReplacement()
        if (runtime.closed || runtime.sessionBackgrounded || attempts.reconnectGeneration != generation) return@intent
        val owner = SessionConnectionAttempts.AutomaticReconnectOwner(generation, attempt)
        attempts.automaticConnectOwner = owner
        attempts.trackConnectJob(
            connectFlow().connectInternal(state.connection.hostId, profile, allowFromDisconnected = true, automaticOwner = owner),
        )
    }

    /** A replacement connection starts with fresh media; export only the retired immutable capture. */
    private suspend fun SessionSyntax.retireMediaForEngineReplacement() {
        val capture = suspendRunCatching { sessionMedia.retireLocalMedia() }.getOrNull()
        reduce {
            state.copy(
                media = state.media.copy(
                    audioEnabled = false,
                    recordingEnabled = false,
                ),
            )
        }
        if (capture != null) {
            runtime.teardownScope.launch {
                val saved = suspendRunCatching { sessionMedia.exportRecording(capture) }.getOrNull()
                val path = saved?.exportedPath ?: saved?.path
                if (path != null) host.intent { postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_session_saved_to, path))) }
            }
        }
    }

    fun retryConnect(): Job {
        val retryOwner = attempts.retire()
        attempts.reconnectGeneration++
        attempts.automaticConnectOwner = null
        attempts.deferredConnectionEvent = null
        attempts.lastAutoReconnectMessage = null
        attempts.lastAutoReconnectConfig = null
        adaptiveQuality.retireDelivery()
        return host.intent {
            if (!attempts.owns(retryOwner, null)) return@intent
            adaptiveQuality.stop()
            performanceComparison.stop()
            attempts.autoReconnectJob?.cancel()
            attempts.autoReconnectJob = null
            attempts.autoReconnectAttempts = 0
            val hostId = state.connection.hostId
            val profile = runtime.lastProfile ?: return@intent
            engineObserver().stopObserving()
            channels.publishRemoteCursor(null)
            runtime.retireEngine(runtime.engineLease)
            channels.retireStream()
            videoHealth.reset(armNow = false)
            retireMediaForEngineReplacement()
            if (!attempts.owns(retryOwner, null)) return@intent
            reduce {
                if (!attempts.owns(retryOwner, null)) return@reduce state
                state.copy(
                    connection = state.connection.copy(
                        connectionStatus = if (state.connection.connectionStatus ==
                            ConnectionStatus.DISCONNECTED
                        ) {
                            ConnectionStatus.DISCONNECTED
                        } else {
                            ConnectionStatus.RECONNECTING
                        },
                        errorMessage = null,
                    ),
                )
            }
            if (!attempts.owns(retryOwner, null)) return@intent
            attempts.trackConnectJob(
                connectFlow().connectInternal(hostId, profile, companionMode = runtime.companionSession, allowFromDisconnected = true),
            )
        }
    }

    fun disconnect(): Job {
        adaptiveQuality.retireDelivery()
        // Invalidate the pending connect before enqueueing cleanup.
        attempts.activeConnectJob?.cancel()
        attempts.activeConnectJob = null
        val disconnectOwner = attempts.retire()
        val engineToTeardown = runtime.engineLease
        attempts.reconnectGeneration++
        attempts.automaticConnectOwner = null
        attempts.deferredConnectionEvent = null
        attempts.lastAutoReconnectMessage = null
        attempts.lastAutoReconnectConfig = null
        return host.intent {
            runtime.retireEngine(engineToTeardown, stopAudio = true)
            if (!attempts.owns(disconnectOwner, null)) return@intent
            adaptiveQuality.stop()
            performanceComparison.stop()
            // A second back press must not run a second cleanup pass or emit a
            // second Disconnected side effect.
            if (state.connection.connectionStatus == ConnectionStatus.DISCONNECTED && engineToTeardown == null) {
                return@intent
            }
            val hostId = state.connection.hostId
            channels.retireStream()
            videoHealth.reset(armNow = false)
            interactionLogger.action("screen.session", "session.disconnect", mapOf("host_id" to hostId))
            sunshine().stopForDisconnect()
            attempts.autoReconnectJob?.cancel()
            attempts.autoReconnectJob = null
            attempts.autoReconnectAttempts = 0
            engineObserver().stopObserving()
            channels.publishRemoteCursor(null)
            val stoppedRecording = suspendRunCatching { sessionMedia.retireLocalMedia() }.getOrNull()
            adaptiveQuality.resetLevel()
            reduce {
                if (!attempts.owns(disconnectOwner, null)) return@reduce state
                state.copy(
                    connection = state.connection.copy(
                        connectionStatus = ConnectionStatus.DISCONNECTED,
                        pendingVncAuth = null,
                        pendingRdpAuth = null,
                        pendingCertTrust = null,
                    ),
                    display = state.display.copy(
                        viewportPresetBarVisible = false,
                    ),
                    transfers = state.transfers.copy(
                        clipboardSyncActive = false,
                        clipboardPreview = null,
                        fileTransfers = interruptFileTransfers(state.transfers.fileTransfers),
                    ),
                    media = state.media.copy(
                        audioEnabled = false,
                        recordingEnabled = false,
                    ),
                    performance = state.performance.copy(
                        adaptiveQualityActive = false,
                    ),
                )
            }
            if (attempts.owns(disconnectOwner, null)) {
                interactionLogger.clearSessionContext()
                postSideEffect(SessionSideEffect.Disconnected)
            }
            if (stoppedRecording != null) {
                // Export owns an immutable capture; it cannot stop replacement media.
                runtime.teardownScope.launch {
                    val stop = suspendRunCatching { sessionMedia.exportRecording(stoppedRecording) }.getOrNull()
                    val exported = stop?.exportedPath
                    val saved = stop?.path
                    if (exported != null) {
                        host.intent { postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_session_exported_to, exported))) }
                    } else if (saved != null) {
                        host.intent { postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_session_saved_to, saved))) }
                    }
                }
            }
        }
    }

    /**
     * Composition lifecycle cleanup. Unlike [disconnect], this does not emit a
     * navigation side effect; it closes native/session resources and then
     * cancels every collector owned by this factory-scoped model.
     *
     * Seal the engine and foreground admission on the composition thread.
     * Closing a window captures its exact engine even if the cleanup intent
     * times out. Teardown runs outside the cancelled session scope.
     */
    fun close() {
        if (!runtime.seal()) return
        val lease = runtime.engineLease
        attempts.retire()
        adaptiveQuality.stop()
        channels.framePublication.retire()
        attempts.activeConnectJob?.cancel()
        attempts.activeConnectJob = null
        sunshine().close()
        runtime.teardownScope.launch {
            performanceComparison.stop()
            var stoppedRecording: SessionMediaServices.CapturedRecording? = null
            val captured =
                withTimeoutOrNull(2_000) {
                    host.intent {
                        if (!runtime.closed) return@intent
                        engineObserver().stopObserving()
                        channels.publishRemoteCursor(null)
                        attempts.autoReconnectJob?.cancel()
                        attempts.autoReconnectJob = null
                        adaptiveQuality.cancelLevelJob()
                        stoppedRecording = sessionMedia.retireLocalMedia()
                    }.join()
                    true
                } == true
            if (!captured) interactionLogger.lifecycle("session.teardown_snapshot_timeout")
            runtime.lifecycleJob.cancel()
            runtime.retireEngine(lease, stopAudio = true)?.join()
            stoppedRecording?.let { suspendRunCatching { sessionMedia.exportRecording(it) } }
            sessionMedia.close()
        }
    }

    fun onSessionBackground() {
        if (runtime.closed || (runtime.sessionBackgrounded && !foregroundResuming)) return
        runtime.sessionBackgrounded = true
        visibilityGeneration++
        foregroundResuming = false
        val lease = runtime.engineLease
        val owner = lease?.engine
        owner?.setAppForeground(false)
        attempts.reconnectGeneration++
        attempts.autoReconnectJob?.cancel()
        attempts.autoReconnectJob = null
        if (attempts.automaticConnectOwner != null) attempts.activeConnectJob?.cancel()
        attempts.automaticConnectOwner = null
        sunshine().stopSunshineStream(resumeOnForeground = true)
        backgroundCleanupJob = host.intent {
            // Recovery feedback can retire a retry generation while this cleanup
            // is queued. Held input still belongs to the captured engine.
            fun ownsBackground() = !runtime.closed &&
                runtime.sessionBackgrounded &&
                runtime.engineLease?.let { it === lease } != false
            if (!ownsBackground()) return@intent
            if (runtime.engineLease === lease) {
                releaseHeldInput()
                if (runtime.engineLease === lease) sessionInput.flushModifiers(owner)
            }
            if (!ownsBackground()) return@intent
            if (with(attempts) { publishTerminalOutcome() }) return@intent
            if (attempts.lastAutoReconnectMessage != null && state.connection.connectionStatus == ConnectionStatus.CONNECTING) {
                reduce {
                    if (!ownsBackground()) return@reduce state
                    state.copy(
                        connection = state.connection.copy(
                            connectionStatus = ConnectionStatus.RECONNECTING,
                        ),
                    )
                }
            }
        }
    }

    fun onSessionForeground() {
        if (runtime.closed || !runtime.sessionBackgrounded || foregroundResuming) return
        foregroundResuming = true
        val visibilityOwner = ++visibilityGeneration
        val generation = attempts.reconnectGeneration
        val hostId = host.container.stateFlow.value.connection.hostId
        runtime.scope.launch {
            // Release the previous foreground's held keys before new input is
            // admitted; repeated foreground notifications share this recovery.
            backgroundCleanupJob?.join()
            if (runtime.closed || visibilityGeneration != visibilityOwner) return@launch
            runtime.sessionBackgrounded = false
            foregroundResuming = false
            runtime.engine?.setAppForeground(true)
            sunshine().resumeSunshineStream()
            host.intent {
                if (runtime.closed ||
                    runtime.sessionBackgrounded ||
                    state.connection.hostId != hostId ||
                    runtime.lastProfile == null
                ) {
                    return@intent
                }
                if (with(attempts) { publishTerminalOutcome() }) return@intent
                val deferred = attempts.deferredConnectionEvent
                attempts.deferredConnectionEvent = null
                if (deferred != null) {
                    onEngineConnectionEvent(deferred.first, deferred.second)
                    return@intent
                }
                if (attempts.reconnectGeneration != generation) return@intent
                if (state.connection.connectionStatus == ConnectionStatus.RECONNECTING ||
                    state.connection.connectionStatus == ConnectionStatus.ERROR
                ) {
                    attempts.lastAutoReconnectMessage?.let { scheduleAutoReconnect(it, resumeImmediately = true) }
                }
            }
        }
    }
}
