package com.lumina.engine.sunshine

import com.lumina.domain.model.SessionDiagnosticReport
import kotlinx.coroutines.flow.StateFlow

data class SunshineStreamRequest(
    val host: String,
    val identityJson: String,
    val codec: String,
    val width: Int = 1280,
    val height: Int = 720,
    val fps: Int = 30,
    val bitrateKbps: Int = 6000,
)

/** Capabilities backed by the platform's native Sunshine session and presenter. */
enum class SunshinePlaybackCapability {
    VIDEO,
    AUDIO,
}

/** Raised when a platform cannot safely provide a requested Sunshine capability. */
class SunshineUnsupportedCapabilityException(val capability: SunshinePlaybackCapability, val platform: String, operation: String) :
    UnsupportedOperationException(
        "Sunshine ${capability.name.lowercase()} playback is unavailable on $platform for $operation",
    )

/**
 * Typed admission for one input batch offered to the Sunshine session.
 * A `Unit` return cannot distinguish "enqueued on the live session" from
 * "dropped because the stream was gone": callers that retry or record
 * delivery outcomes MUST consult this result instead of assuming success.
 */
sealed class InputAdmission {
    /**
     * The batch was enqueued and will be carried by the backend session
     * instance identified by [sessionGeneration]. Events are drained
     * asynchronously; per-event delivery truth requires
     * `SunshineSession.sendInputsAwaitingDelivery`.
     */
    data class Accepted(val sessionGeneration: Long) : InputAdmission()

    /** Nothing was enqueued; [reason] names the owner/intent/phase gate that refused the batch. */
    data class Rejected(val reason: String) : InputAdmission()

    /**
     * The input queue was saturated. The session transitioned to FAILED (that
     * state transition still happens) and nothing was sent.
     */
    data class SessionFailed(val reason: String) : InputAdmission()
}

/**
 * Delivery truth for one input batch whose drain was awaited on the Sunshine
 * route: enqueue-level refusal ([NotAdmitted]), full drain ([Delivered]), or
 * a mid-batch stop where only a known prefix reached the backend
 * ([PartiallyDelivered]) — an outcome the UI must treat as uncertain, never
 * as a quiet success or a clean failure.
 */
sealed class SunshineInputDelivery {
    /** Admission followed by a full drain on session [sessionGeneration]. */
    data class Delivered(val sessionGeneration: Long) : SunshineInputDelivery()

    /**
     * Admission succeeded, but only [delivered] events of the batch (in batch
     * order) reached the backend before the stop named by [reason]: a native
     * send failed (session now FAILED, [error] carries it) or the session was
     * replaced/stopped mid-drain (its teardown releases the rest).
     */
    data class PartiallyDelivered(val sessionGeneration: Long, val delivered: Int, val reason: String, val error: Throwable?) :
        SunshineInputDelivery()

    /** The batch was never enqueued: [admission] is the typed refusal. */
    data class NotAdmitted(val admission: InputAdmission) : SunshineInputDelivery()
}

enum class SunshineStreamPhase { IDLE, WAITING_FOR_SURFACE, CONNECTING, STREAMING, FAILED }

data class SunshineAudioHealth(
    val available: Boolean = false,
    val transportDrops: Long = 0,
    val opusPackets: Long = 0,
    val fecPackets: Long = 0,
    val recoveredPackets: Long = 0,
    val malformedPackets: Long = 0,
    val jitterDrops: Long = 0,
    val playbackDrops: Long = 0,
    val sinkFailures: Long = 0,
    val error: String? = null,
)

data class SunshineStreamState(
    val phase: SunshineStreamPhase = SunshineStreamPhase.IDLE,
    /** Generation of the backend session this state describes; 0 when none. A stream restart allocates a new one. */
    val sessionGeneration: Long = 0,
    val decodedFrames: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val error: String? = null,
    val diagnostic: SunshineSessionDiagnostic? = null,
    /** Safe, structured route/codec/frame/recovery evidence for advanced UI. */
    val diagnosticReport: SessionDiagnosticReport? = null,
    val recoveryState: SunshineSessionRecoveryState = SunshineSessionRecoveryState.NONE,
    val lastFrame: SunshineScreenshot? = null,
    /** The desktop native view failed over to its RGBA/Skia fallback this session. */
    val nativePresentationFallback: Boolean = false,
    val audioHealth: SunshineAudioHealth = SunshineAudioHealth(),
)

data class SunshineScreenshot(val width: Int, val height: Int, val rgba: ByteArray, val stride: Int)

sealed class SunshineInputEvent {
    data class MoveAbsolute(val x: Float, val y: Float) : SunshineInputEvent()
    data class MoveRelative(val dx: Float, val dy: Float) : SunshineInputEvent()
    data class Button(val button: Int, val pressed: Boolean) : SunshineInputEvent()
    data class Scroll(val dx: Float, val dy: Float) : SunshineInputEvent()
    data class Key(val keyCode: Int, val pressed: Boolean) : SunshineInputEvent()
    data class Text(val text: String) : SunshineInputEvent()
}

/** One controller owns one stream and its presentation surface. Close with its UI owner. */
expect class SunshineStreamController() {
    val state: StateFlow<SunshineStreamState>
    fun start(request: SunshineStreamRequest)
    fun stop()

    /** Typed enqueue-level admission; fire-and-forget callers may ignore the result. */
    fun sendInput(event: SunshineInputEvent): InputAdmission

    fun sendInputs(events: List<SunshineInputEvent>): InputAdmission

    /**
     * Enqueue and await the batch's drain on the session identified by
     * [onlySessionGeneration]; a replaced/stopped session refuses the batch
     * instead of silently re-routing it to the new backend.
     */
    suspend fun sendInputsAwaitingDelivery(events: List<SunshineInputEvent>, onlySessionGeneration: Long): SunshineInputDelivery
    fun close()
}

expect suspend fun SunshineStreamController.captureScreenshot(): SunshineScreenshot?

expect suspend fun sunshineGenerateClientIdentity(deviceName: String): String
expect suspend fun sunshinePairClient(host: String, pin: String, identityJson: String): String

/** Codecs the local platform can decode for a Sunshine surface. */
expect fun sunshineAvailableCodecs(): Set<String>

/** Native Sunshine playback capabilities actually available on this platform. */
expect fun sunshinePlaybackCapabilities(): Set<SunshinePlaybackCapability>
