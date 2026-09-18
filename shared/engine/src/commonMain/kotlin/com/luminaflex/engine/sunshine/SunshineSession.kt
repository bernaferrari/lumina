package com.luminaflex.engine.sunshine

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlin.time.TimeSource

/** Platform code owns packet decoding and presentation, never session policy. */
data class SunshineDecodedFrame(val width: Int, val height: Int, val decodedCount: Long = 1)
interface SunshineSessionConnection {
    suspend fun poll(): SunshineDecodedFrame?
    suspend fun sendInput(event: SunshineInputEvent)
    suspend fun close()
}
interface SunshineSessionBackend<S> {
    suspend fun open(request: SunshineStreamRequest, surface: S): SunshineSessionConnection
}

/** The host has an active session that this paired client could not resume. */
class SunshineHostBusyException : Exception()

/** Shared Android/iOS lifecycle. Replacement waits for native cleanup before opening. */
class SunshineSession<S>(private val backend: SunshineSessionBackend<S>) {
    private class Request(val config: SunshineStreamRequest)
    private data class Intent<S>(val request: Request? = null, val surface: S? = null, val closed: Boolean = false)
    private data class Active<S>(val intent: Intent<S>, val connection: SunshineSessionConnection)
    private data class Input<S>(val active: Active<S>, val event: SunshineInputEvent)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val intent = MutableStateFlow(Intent<S>())
    private val active = MutableStateFlow<Active<S>?>(null)
    private val failedRequest = MutableStateFlow<Request?>(null)
    private val mutableState = MutableStateFlow(SunshineStreamState())
    private val inputs = Channel<Input<S>>(256)
    val state: StateFlow<SunshineStreamState> = mutableState.asStateFlow()

    init {
        scope.launch {
            for (input in inputs) {
                if (active.value !== input.active || intent.value !== input.active.intent || state.value.phase != SunshineStreamPhase.STREAMING) continue
                try { input.active.connection.sendInput(input.event) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { fail(input.active.intent, "Sunshine input stopped. Reconnect to try again.") }
            }
        }
        scope.launch {
            intent.collectLatest { current ->
                val request = current.request
                if (current.closed || request == null) {
                    mutableState.value = SunshineStreamState()
                    return@collectLatest
                }
                if (failedRequest.value === request) return@collectLatest
                val output = current.surface
                if (output == null) {
                    mutableState.value = SunshineStreamState(SunshineStreamPhase.WAITING_FOR_SURFACE, width = request.config.width, height = request.config.height)
                    return@collectLatest
                }
                var connection: SunshineSessionConnection? = null
                try {
                    mutableState.value = SunshineStreamState(SunshineStreamPhase.CONNECTING, width = request.config.width, height = request.config.height)
                    connection = backend.open(request.config, output)
                    ensureActive()
                    val owner = Active(current, connection)
                    active.value = owner
                    var frames = 0L
                    var lastFrame = TimeSource.Monotonic.markNow()
                    while (currentCoroutineContext().isActive && intent.value === current && failedRequest.value !== request) {
                        check(lastFrame.elapsedNow().inWholeMilliseconds < 15_000) { "No video frames arrived. Check the connection and retry." }
                        val frame = connection.poll()
                        ensureActive()
                        if (intent.value !== current || failedRequest.value === request) break
                        if (frame != null && frame.decodedCount > 0) {
                            frames += frame.decodedCount
                            lastFrame = TimeSource.Monotonic.markNow()
                            mutableState.value = SunshineStreamState(SunshineStreamPhase.STREAMING, frames, frame.width, frame.height)
                        } else delay(8)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: SunshineHostBusyException) {
                    fail(current, "Sunshine has an active session that could not be resumed.")
                }
                catch (_: Exception) { fail(current, "Sunshine video stopped. Check the connection and decoder support, then retry.") }
                finally {
                    active.value?.takeIf { it.intent === current }?.let { active.compareAndSet(it, null) }
                    withContext(NonCancellable) { runCatching { connection?.close() } }
                }
            }
        }
    }

    fun start(request: SunshineStreamRequest) {
        require(request.host.isNotBlank() && request.identityJson.isNotBlank())
        require(request.codec in setOf("av1", "hevc", "h264"))
        require(request.width in 1..7680 && request.height in 1..4320)
        require(request.fps in 1..120 && request.bitrateKbps in 1..100_000)
        // A new identity makes retrying identical settings an explicit new attempt.
        val newRequest = Request(request)
        intent.update { check(!it.closed) { "Sunshine controller is closed" }; it.copy(request = newRequest) }
    }
    fun attachSurface(surface: S) { intent.update { if (it.closed || it.surface === surface) it else it.copy(surface = surface) } }
    fun detachSurface(surface: S) { intent.update { if (it.surface === surface) it.copy(surface = null) else it } }
    fun stop() { intent.update { it.copy(request = null) } }
    fun sendInput(event: SunshineInputEvent) {
        val owner = active.value ?: return
        if (owner.intent !== intent.value || state.value.phase != SunshineStreamPhase.STREAMING) return
        if (inputs.trySend(Input(owner, event)).isFailure) fail(owner.intent, "Input could not keep up. Reconnect to try again.")
    }
    private fun fail(owner: Intent<S>, message: String) {
        if (intent.value !== owner) return
        failedRequest.value = owner.request
        mutableState.value = SunshineStreamState(SunshineStreamPhase.FAILED, error = message)
    }
    fun close() {
        intent.update { it.copy(request = null, surface = null, closed = true) }
        mutableState.value = SunshineStreamState()
        inputs.close()
        scope.cancel() // collectLatest's non-cancellable cleanup releases held native input.
    }
}
