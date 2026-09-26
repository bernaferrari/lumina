package com.lumina.engine.sunshine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.time.TimeSource

/** Platform code owns packet decoding and presentation, never session policy. */
data class SunshineDecodedFrame(
    val width: Int,
    val height: Int,
    val decodedCount: Long = 1,
    /** Optional CPU-readable RGBA output for platforms without a native surface. */
    val rgba: ByteArray? = null,
    val stride: Int = width * 4,
)
interface SunshineSessionConnection {
    val encoderName: String? get() = null
    val decoderName: String? get() = null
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
    private data class Input<S>(val active: Active<S>, val events: List<SunshineInputEvent>)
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
                if (active.value !== input.active ||
                    intent.value !== input.active.intent ||
                    state.value.phase != SunshineStreamPhase.STREAMING
                ) {
                    continue
                }
                try {
                    for (event in input.events) {
                        if (active.value !== input.active ||
                            intent.value !== input.active.intent ||
                            state.value.phase != SunshineStreamPhase.STREAMING
                        ) {
                            break
                        }
                        input.active.connection.sendInput(event)
                    }
                } catch (timeout: TimeoutCancellationException) {
                    fail(input.active.intent, timeout, SunshineFailureContext.INPUT)
                } catch (
                    cancelled: CancellationException,
                ) {
                    throw cancelled
                } catch (error: Exception) {
                    fail(input.active.intent, error, SunshineFailureContext.INPUT)
                }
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
                    mutableState.value = SunshineStreamState(
                        phase = SunshineStreamPhase.WAITING_FOR_SURFACE,
                        width = request.config.width,
                        height = request.config.height,
                        diagnosticReport = reportFor(request.config),
                    )
                    return@collectLatest
                }
                var connection: SunshineSessionConnection? = null
                try {
                    mutableState.value = SunshineStreamState(
                        phase = SunshineStreamPhase.CONNECTING,
                        width = request.config.width,
                        height = request.config.height,
                        diagnosticReport = reportFor(request.config),
                    )
                    connection = backend.open(request.config, output)
                    ensureActive()
                    val owner = Active(current, connection)
                    active.value = owner
                    var frames = 0L
                    var lastFrame = TimeSource.Monotonic.markNow()
                    while (currentCoroutineContext().isActive && intent.value === current && failedRequest.value !== request) {
                        check(lastFrame.elapsedNow().inWholeMilliseconds < 15_000) {
                            "No video frames arrived. Check the connection and retry."
                        }
                        val frame = connection.poll()
                        ensureActive()
                        if (intent.value !== current || failedRequest.value === request) break
                        if (frame != null && frame.decodedCount > 0) {
                            frames += frame.decodedCount
                            lastFrame = TimeSource.Monotonic.markNow()
                            mutableState.value = SunshineStreamState(
                                phase = SunshineStreamPhase.STREAMING,
                                decodedFrames = frames,
                                width = frame.width,
                                height = frame.height,
                                diagnosticReport = reportFor(
                                    request.config,
                                    selected = true,
                                    frameAgeMs = 0.0,
                                    observedWidth = frame.width,
                                    observedHeight = frame.height,
                                    encoderName = connection.encoderName,
                                    decoderName = connection.decoderName,
                                ),
                                lastFrame = frame.rgba?.let { rgba ->
                                    SunshineScreenshot(frame.width, frame.height, rgba, frame.stride)
                                },
                            )
                        } else {
                            delay(8)
                        }
                    }
                } catch (timeout: TimeoutCancellationException) {
                    fail(current, timeout, SunshineFailureContext.STREAM)
                } catch (
                    cancelled: CancellationException,
                ) {
                    throw cancelled
                } catch (error: Exception) {
                    fail(current, error, SunshineFailureContext.STREAM)
                } finally {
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
        intent.update {
            check(!it.closed) { "Sunshine controller is closed" }
            it.copy(request = newRequest)
        }
    }
    fun attachSurface(surface: S) {
        intent.update { if (it.closed || it.surface === surface) it else it.copy(surface = surface) }
    }
    fun detachSurface(surface: S) {
        intent.update { if (it.surface === surface) it.copy(surface = null) else it }
    }
    fun stop() {
        intent.update { it.copy(request = null) }
    }
    fun sendInput(event: SunshineInputEvent) = sendInputs(listOf(event))

    /** A chord is admitted as a unit and cannot interleave with pointer or other key input. */
    fun sendInputs(events: List<SunshineInputEvent>) {
        if (events.isEmpty()) return
        require(events.size <= 32) { "Input batches must be bounded" }
        val owner = active.value ?: return
        if (owner.intent !== intent.value || state.value.phase != SunshineStreamPhase.STREAMING) return
        if (inputs.trySend(Input(owner, events.toList())).isFailure) {
            fail(owner.intent, SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.INPUT_FAILURE))
        }
    }
    private fun fail(owner: Intent<S>, error: Throwable, context: SunshineFailureContext) =
        fail(owner, sunshineSessionDiagnostic(error, context))

    private fun fail(owner: Intent<S>, diagnostic: SunshineSessionDiagnostic) {
        if (intent.value !== owner) return
        failedRequest.value = owner.request
        val request = owner.request?.config
        mutableState.value = SunshineStreamState(
            phase = SunshineStreamPhase.FAILED,
            error = diagnostic.userMessage,
            diagnostic = diagnostic,
            diagnosticReport = request?.let { reportFor(it, diagnostic = diagnostic) },
            recoveryState = diagnostic.recoveryState,
        )
    }

    private fun reportFor(
        request: SunshineStreamRequest,
        diagnostic: SunshineSessionDiagnostic? = null,
        selected: Boolean = false,
        frameAgeMs: Double? = null,
        observedWidth: Int? = null,
        observedHeight: Int? = null,
        encoderName: String? = null,
        decoderName: String? = null,
    ) = sunshineDiagnosticReport(
        SunshineDiagnosticReportInput(
            requestedCodec = request.codec,
            selectedCodec = request.codec.takeIf { selected },
            availableCodecs = request.codec.takeIf { selected }?.let(::setOf).orEmpty(),
            codecAvailabilityKnown = selected,
            frameAgeMs = frameAgeMs,
            requestedWidth = request.width,
            requestedHeight = request.height,
            observedWidth = observedWidth,
            observedHeight = observedHeight,
            encoderName = encoderName,
            decoderName = decoderName,
            diagnostic = diagnostic,
        ),
    )
    fun close() {
        intent.update { it.copy(request = null, surface = null, closed = true) }
        mutableState.value = SunshineStreamState()
        inputs.close()
        scope.cancel() // collectLatest's non-cancellable cleanup releases held native input.
    }
}
