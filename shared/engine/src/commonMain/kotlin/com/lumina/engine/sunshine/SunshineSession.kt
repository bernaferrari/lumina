package com.lumina.engine.sunshine

import com.lumina.domain.coroutines.suspendRunCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
    /** Native desktop presentation failed over to RGBA after a view was attached. */
    val nativePresentationFallback: Boolean = false,
)
interface SunshineSessionConnection {
    val encoderName: String? get() = null
    val decoderName: String? get() = null
    fun audioHealth(): SunshineAudioHealth = SunshineAudioHealth()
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
    private class Request(val config: SunshineStreamRequest, val generation: Long)
    private data class Intent<S>(val request: Request? = null, val surface: S? = null, val closed: Boolean = false)
    private data class Active<S>(val intent: Intent<S>, val connection: SunshineSessionConnection, val sessionGeneration: Long)

    /** Drain outcome for one awaited batch; delivered counts original events in batch order. */
    private class BatchOutcome(val delivered: Int, val error: Throwable?, val abandoned: Boolean)

    private data class Input<S>(
        val active: Active<S>,
        val events: List<SunshineInputEvent>,
        val completion: CompletableDeferred<BatchOutcome>?,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val intent = MutableStateFlow(Intent<S>())
    private val active = MutableStateFlow<Active<S>?>(null)
    private val failedRequest = MutableStateFlow<Request?>(null)
    private val generationCounter = MutableStateFlow(0L)
    private val mutableState = MutableStateFlow(SunshineStreamState())
    private val inputs = Channel<Input<S>>(256)
    val state: StateFlow<SunshineStreamState> = mutableState.asStateFlow()

    init {
        scope.launch {
            try {
                for (input in inputs) {
                    var delivered = 0
                    var failure: Throwable? = null
                    var abandoned = false
                    fun stale() = active.value !== input.active ||
                        intent.value !== input.active.intent ||
                        state.value.phase != SunshineStreamPhase.STREAMING
                    if (stale()) {
                        abandoned = true
                    } else {
                        try {
                            for (event in input.events) {
                                if (stale()) {
                                    abandoned = true
                                    break
                                }
                                input.active.connection.sendInput(event)
                                delivered++
                            }
                        } catch (timeout: TimeoutCancellationException) {
                            failure = timeout
                            fail(input.active.intent, timeout, SunshineFailureContext.INPUT)
                        } catch (
                            cancelled: CancellationException,
                        ) {
                            // The consumer is dying (session close): report the
                            // prefix that did reach the backend as abandoned and
                            // leave the rest to the connection's teardown.
                            input.completion?.complete(BatchOutcome(delivered, null, abandoned = true))
                            throw cancelled
                        } catch (error: Exception) {
                            failure = error
                            fail(input.active.intent, error, SunshineFailureContext.INPUT)
                        }
                    }
                    input.completion?.complete(BatchOutcome(delivered, failure, abandoned))
                }
            } finally {
                // close() cancels this consumer with batches still buffered:
                // their awaiters must learn the batch never drained (the
                // teardown raises held input) instead of hanging forever.
                while (true) {
                    val leftover = inputs.tryReceive().getOrNull() ?: break
                    leftover.completion?.complete(BatchOutcome(0, null, abandoned = true))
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
                        sessionGeneration = request.generation,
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
                        sessionGeneration = request.generation,
                        width = request.config.width,
                        height = request.config.height,
                        diagnosticReport = reportFor(request.config),
                    )
                    connection = backend.open(request.config, output)
                    ensureActive()
                    val owner = Active(current, connection, request.generation)
                    active.value = owner
                    var frames = 0L
                    var lastFrame = TimeSource.Monotonic.markNow()
                    var lastAudioCheck = TimeSource.Monotonic.markNow()
                    while (currentCoroutineContext().isActive && intent.value === current && failedRequest.value !== request) {
                        check(lastFrame.elapsedNow().inWholeMilliseconds < 15_000) {
                            "No video frames arrived. Check the connection and retry."
                        }
                        val frame = connection.poll()
                        ensureActive()
                        if (intent.value !== current || failedRequest.value === request) break
                        if (lastAudioCheck.elapsedNow().inWholeMilliseconds >= 1_000) {
                            val audio = connection.audioHealth()
                            mutableState.update { it.copy(audioHealth = audio) }
                            lastAudioCheck = TimeSource.Monotonic.markNow()
                        }
                        if (frame != null && frame.decodedCount > 0) {
                            frames += frame.decodedCount
                            lastFrame = TimeSource.Monotonic.markNow()
                            val fallback =
                                mutableState.value.nativePresentationFallback || frame.nativePresentationFallback
                            mutableState.value = SunshineStreamState(
                                phase = SunshineStreamPhase.STREAMING,
                                sessionGeneration = request.generation,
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
                                } ?: mutableState.value.lastFrame,
                                nativePresentationFallback = fallback,
                                audioHealth = mutableState.value.audioHealth,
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
                    withContext(NonCancellable) { suspendRunCatching { connection?.close() } }
                }
            }
        }
    }

    fun start(request: SunshineStreamRequest) {
        require(request.host.isNotBlank() && request.identityJson.isNotBlank())
        require(request.codec in setOf("av1", "hevc", "h264"))
        require(request.width in 1..7680 && request.height in 1..4320)
        require(request.fps in 1..120 && request.bitrateKbps in 1..100_000)
        // A new identity (fresh generation) makes retrying identical settings
        // an explicit new attempt: batches pinned to the previous generation
        // are refused instead of silently riding the replacement.
        val newRequest = Request(request, nextSessionGeneration())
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
    fun sendInput(event: SunshineInputEvent): InputAdmission = sendInputs(listOf(event))

    /** A chord is admitted as a unit and cannot interleave with pointer or other key input. */
    fun sendInputs(events: List<SunshineInputEvent>): InputAdmission = enqueueInputs(events, null, null)

    /**
     * Admission plus drain truth. [onlySessionGeneration] pins the batch to
     * one backend instance: a replaced session refuses it (the caller learns
     * the replacement happened) instead of quietly delivering it to the new
     * native session. Awaiters are completed even when the consumer dies
     * (close/teardown) — an abandoned batch reports its delivered prefix.
     */
    suspend fun sendInputsAwaitingDelivery(events: List<SunshineInputEvent>, onlySessionGeneration: Long? = null): SunshineInputDelivery {
        val completion = CompletableDeferred<BatchOutcome>()
        return when (val admission = enqueueInputs(events, onlySessionGeneration, completion)) {
            is InputAdmission.Accepted -> completion.await().let { outcome ->
                when {
                    outcome.error == null && !outcome.abandoned ->
                        SunshineInputDelivery.Delivered(admission.sessionGeneration)

                    outcome.error != null ->
                        SunshineInputDelivery.PartiallyDelivered(
                            sessionGeneration = admission.sessionGeneration,
                            delivered = outcome.delivered,
                            reason = outcome.error.message ?: "Remote input stopped.",
                            error = outcome.error,
                        )

                    else ->
                        SunshineInputDelivery.PartiallyDelivered(
                            sessionGeneration = admission.sessionGeneration,
                            delivered = outcome.delivered,
                            reason = "The Sunshine stream was replaced or stopped before the batch finished; " +
                                "the replaced session's teardown releases its held input.",
                            error = null,
                        )
                }
            }

            is InputAdmission.Rejected -> SunshineInputDelivery.NotAdmitted(admission)
            is InputAdmission.SessionFailed -> SunshineInputDelivery.NotAdmitted(admission)
        }
    }

    private fun enqueueInputs(
        events: List<SunshineInputEvent>,
        onlySessionGeneration: Long?,
        completion: CompletableDeferred<BatchOutcome>?,
    ): InputAdmission {
        if (events.isEmpty()) return InputAdmission.Rejected("The input batch was empty.")
        require(events.size <= 32) { "Input batches must be bounded" }
        val owner = active.value ?: return InputAdmission.Rejected("No Sunshine session is carrying input.")
        if (onlySessionGeneration != null && onlySessionGeneration != owner.sessionGeneration) {
            return InputAdmission.Rejected(
                "The Sunshine session was replaced; the batch was refused for its original session.",
            )
        }
        if (owner.intent !== intent.value) {
            return InputAdmission.Rejected("The Sunshine session was replaced before the batch was admitted.")
        }
        if (state.value.phase != SunshineStreamPhase.STREAMING) {
            return InputAdmission.Rejected("The Sunshine stream is not carrying input (${state.value.phase.name}).")
        }
        if (inputs.trySend(Input(owner, events.toList(), completion)).isFailure) {
            val diagnostic = SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.INPUT_FAILURE)
            fail(owner.intent, diagnostic)
            return InputAdmission.SessionFailed(diagnostic.userMessage)
        }
        return InputAdmission.Accepted(owner.sessionGeneration)
    }

    /** Monotonic backend-session identity; CAS-retried so every start() gets a distinct generation. */
    private fun nextSessionGeneration(): Long {
        while (true) {
            val current = generationCounter.value
            if (generationCounter.compareAndSet(current, current + 1)) return current + 1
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
            sessionGeneration = owner.request?.generation ?: 0,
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
