package com.luminaflex.engine.sunshine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** A decoded frame notification produced by a platform Sunshine backend. */
data class SunshineDecodedFrame(val width: Int, val height: Int, val decodedCount: Long = 1)

interface SunshineSessionConnection {
    suspend fun poll(): SunshineDecodedFrame?
    suspend fun sendInput(event: SunshineInputEvent)
    suspend fun close()
}

/** Platform adapter: native negotiation, decode, and surface presentation stay here. */
interface SunshineSessionBackend<S> {
    suspend fun open(request: SunshineStreamRequest, surface: S): SunshineSessionConnection
}

/** Common lifecycle, stale-attempt protection, bounded input ordering, and timeout handling. */
class SunshineSession<S>(
    private val backend: SunshineSessionBackend<S>,
    parentScope: CoroutineScope? = null,
) {
    private val scope = parentScope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val generation = MutableStateFlow(0L)
    private val requested = MutableStateFlow<SunshineStreamRequest?>(null)
    private val surface = MutableStateFlow<S?>(null)
    private val mutableState = MutableStateFlow(SunshineStreamState())
    private val inputQueue = Channel<Pair<Long, SunshineInputEvent>>(capacity = 256)
    private var streamJob: Job? = null
    private var connection: SunshineSessionConnection? = null
    val state: StateFlow<SunshineStreamState> = mutableState.asStateFlow()

    init {
        scope.launch {
            for ((attempt, event) in inputQueue) {
                if (attempt != generation.value || mutableState.value.phase != SunshineStreamPhase.STREAMING) continue
                val active = connection ?: continue
                runCatching { active.sendInput(event) }.onFailure {
                    if (attempt == generation.value) mutableState.value = SunshineStreamState(SunshineStreamPhase.FAILED, error = "Sunshine input was rejected. Reconnect to try again.")
                }
            }
        }
    }

    fun start(request: SunshineStreamRequest) {
        validate(request)
        generation.update { it + 1 }
        val attempt = generation.value
        requested.value = request
        restart(attempt)
    }

    fun setSurface(value: S?) {
        surface.value = value
        generation.update { it + 1 }
        val attempt = generation.value
        restart(attempt)
    }

    fun stop() {
        generation.update { it + 1 }
        requested.value = null
        streamJob?.cancel(); streamJob = null
        mutableState.value = SunshineStreamState()
    }

    fun sendInput(event: SunshineInputEvent) {
        if (mutableState.value.phase == SunshineStreamPhase.STREAMING) inputQueue.trySend(generation.value to event)
    }

    fun close() {
        stop(); inputQueue.close(); scope.cancel()
    }

    private fun restart(attempt: Long) {
        streamJob?.cancel()
        val request = requested.value
        val output = surface.value
        if (request == null) return
        if (output == null) {
            mutableState.value = SunshineStreamState(SunshineStreamPhase.WAITING_FOR_SURFACE, width = request.width, height = request.height)
            return
        }
        streamJob = scope.launch {
            var opened: SunshineSessionConnection? = null
            try {
                mutableState.value = SunshineStreamState(SunshineStreamPhase.CONNECTING, width = request.width, height = request.height)
                opened = backend.open(request, output)
                if (attempt != generation.value) return@launch
                connection = opened
                val active = opened ?: return@launch
                var decoded = 0L
                var width = request.width
                var height = request.height
                while (true) {
                    ensureActive()
                    val frame = withTimeout(15_000L) { active.poll() }
                    if (attempt != generation.value) return@launch
                    if (frame != null) {
                        decoded += frame.decodedCount
                        width = frame.width
                        height = frame.height
                        mutableState.value = SunshineStreamState(SunshineStreamPhase.STREAMING, decoded, width, height)
                    } else delay(8L)
                }
            } catch (cancelled: CancellationException) { throw cancelled
            } catch (error: Exception) {
                if (attempt == generation.value) mutableState.value = SunshineStreamState(SunshineStreamPhase.FAILED, error = error.message ?: "Sunshine video stopped.")
            } finally {
                withContext(NonCancellable) { runCatching { opened?.close() } }
                if (connection === opened) connection = null
            }
        }
    }

    private fun validate(request: SunshineStreamRequest) {
        require(request.host.isNotBlank() && request.identityJson.isNotBlank())
        require(request.codec in setOf("av1", "hevc", "h264"))
        require(request.width in 1..7680 && request.height in 1..4320)
        require(request.fps in 1..120 && request.bitrateKbps in 1..100_000)
    }
}
