package com.luminaflex.engine.sunshine

import com.luminaflex.domain.model.SessionDiagnosticReport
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
class SunshineUnsupportedCapabilityException(
    val capability: SunshinePlaybackCapability,
    val platform: String,
    operation: String,
) : UnsupportedOperationException(
        "Sunshine ${capability.name.lowercase()} playback is unavailable on $platform for $operation",
    )

enum class SunshineStreamPhase { IDLE, WAITING_FOR_SURFACE, CONNECTING, STREAMING, FAILED }

data class SunshineStreamState(
    val phase: SunshineStreamPhase = SunshineStreamPhase.IDLE,
    val decodedFrames: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
    val error: String? = null,
    val diagnostic: SunshineSessionDiagnostic? = null,
    /** Safe, structured route/codec/frame/recovery evidence for advanced UI. */
    val diagnosticReport: SessionDiagnosticReport? = null,
    val recoveryState: SunshineSessionRecoveryState = SunshineSessionRecoveryState.NONE,
    val lastFrame: SunshineScreenshot? = null,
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
    fun sendInput(event: SunshineInputEvent)
    fun sendInputs(events: List<SunshineInputEvent>)
    fun close()
}

expect suspend fun SunshineStreamController.captureScreenshot(): SunshineScreenshot?

expect suspend fun sunshineGenerateClientIdentity(deviceName: String): String
expect suspend fun sunshinePairClient(host: String, pin: String, identityJson: String): String

/** Codecs the local platform can decode for a Sunshine surface. */
expect fun sunshineAvailableCodecs(): Set<String>

/** Native Sunshine playback capabilities actually available on this platform. */
expect fun sunshinePlaybackCapabilities(): Set<SunshinePlaybackCapability>
