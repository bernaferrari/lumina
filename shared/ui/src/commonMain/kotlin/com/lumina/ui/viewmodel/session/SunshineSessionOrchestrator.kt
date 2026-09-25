package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.StreamQualityProfile
import com.lumina.domain.model.VideoCodec
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.sunshine.SunshineEndpoint
import com.lumina.engine.sunshine.SunshineProbe
import com.lumina.engine.sunshine.SunshineServerInfo
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamRequest
import com.lumina.engine.sunshine.captureScreenshot
import com.lumina.engine.sunshine.sunshineAvailableCodecs
import com.lumina.engine.sunshine.sunshineGenerateClientIdentity
import com.lumina.engine.sunshine.sunshinePairClient
import com.lumina.ui.platform.copyScreenshotPng
import com.lumina.ui.platform.saveScreenshotPng
import com.lumina.ui.platform.sunshineGeneratePairingPin
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.sunshinePreferredCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.ContainerHost
import kotlin.concurrent.Volatile

/**
 * Sunshine pairing/probe/stream lifecycle, extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel] so the VM only orchestrates the
 * desktop connection. The VM remains the single Orbit source of truth for
 * [SessionUiState]; this orchestrator mutates the Sunshine slice of that state
 * through the shared [ContainerHost] reference and owns the supersession
 * bookkeeping (pairing sequence, start generation, background liveness) that
 * stops stale async work from touching a newer session.
 */
class SunshineSessionOrchestrator(
    private val host: ContainerHost<SessionUiState, SessionSideEffect>,
    private val scope: CoroutineScope,
    private val credentialVault: CredentialVault,
    private val streamController: SunshineStreamController,
    private val companionSessionProvider: () -> Boolean,
    /** Resolves the session's StreamQualityProfile so stream starts carry the configured quality. */
    private val streamQualityProvider: suspend () -> StreamQualityProfile,
) {
    private var pairingJob: Job? = null
    private var pairingSequence = 0L

    /** Prevents a failed automatic start from being retried by recomposition. */
    private var autoStartSession: String? = null

    /** Whether a Sunshine stream was actually live when the app backgrounded; consumed by resume. */
    @Volatile
    private var wasLiveOnBackground = false

    /** Invalidates a probe that is suspended while the app/session is being stopped. */
    @Volatile
    private var startGeneration = 0L

    /** Clears the one-shot auto-start marker before a (re)connect opens a new session. */
    fun resetAutoStartAttempt() {
        autoStartSession = null
    }

    /**
     * Cancels pairing and stops the stream without touching UI state; runs
     * inside the VM's disconnect cleanup intent.
     */
    fun stopForDisconnect() {
        pairingJob?.cancel()
        pairingJob = null
        autoStartSession = null
        startGeneration++
        wasLiveOnBackground = false
        streamController.stop()
    }

    /** Composition teardown: cancels pairing and releases the stream controller. */
    fun close() {
        pairingJob?.cancel()
        streamController.close()
    }

    /** Probe Sunshine before pairing or starting; the preview never implies a live stream. */
    fun probeSunshine() = host.intent {
        val address = sunshineHost(state.resolvedEndpoint)
        val hostId = state.hostId
        val endpoint = state.resolvedEndpoint
        if (address == null) {
            reduce {
                state.copy(
                    sunshineSelectedCodec = null,
                    sunshineErrorMessage = "This connection has no direct Sunshine address yet.",
                )
            }
            return@intent
        }
        probeHost(address).fold(
            onSuccess = { info ->
                val saved = credentialVault.sunshineIdentity(state.hostId) != null
                reduce {
                    if (state.hostId == hostId &&
                        state.resolvedEndpoint == endpoint
                    ) {
                        state.copy(
                            sunshineServerInfo = info,
                            sunshineIdentityAvailable = saved,
                            sunshineSelectedCodec = null,
                            sunshineErrorMessage = null,
                        )
                    } else {
                        state
                    }
                }
            },
            onFailure = { error ->
                reduce {
                    if (state.hostId == hostId &&
                        state.resolvedEndpoint == endpoint
                    ) {
                        state.copy(
                            sunshineSelectedCodec = null,
                            sunshineErrorMessage = error.message ?: "Sunshine could not be reached.",
                        )
                    } else {
                        state
                    }
                }
            },
        )
    }

    /**
     * Enters the current pairing PIN on Sunshine's page for the person, with the Sunshine
     * account they typed. The waiting pairing then completes by itself.
     */
    fun submitSunshinePin(username: String, password: String) = host.intent {
        val pin = state.sunshinePairingPin ?: return@intent
        val address = sunshineHost(state.resolvedEndpoint) ?: return@intent
        reduce { state.copy(sunshineErrorMessage = null) }
        com.lumina.engine.sunshine.sunshineSubmitPin(address, username, password, pin, "Lumina").onFailure { failure ->
            reduce { state.copy(sunshineErrorMessage = failure.message ?: "Couldn’t enter the PIN.") }
        }
    }

    /** Generates Lumina's PIN and immediately starts Sunshine's blocking pairing ladder. */
    fun beginSunshinePairing() = host.intent {
        val address = sunshineHost(state.resolvedEndpoint)
        if (address == null) {
            reduce {
                state.copy(
                    sunshineSelectedCodec = null,
                    sunshineErrorMessage = "This connection has no direct Sunshine address yet.",
                )
            }
            return@intent
        }
        val hostId = state.hostId
        val endpoint = state.resolvedEndpoint
        // The name Sunshine lists this device under; the computer's own name would read backwards.
        val displayName = "Lumina"
        val pin = sunshineGeneratePairingPin()
        val sequence = ++pairingSequence
        reduce {
            state.copy(
                sunshinePairing = true,
                sunshinePairingPin = pin,
                sunshineSelectedCodec = null,
                sunshineErrorMessage = null,
            )
        }
        pairingJob?.cancel()
        pairingJob = scope.launch {
            try {
                val probe = probeHost(address).getOrThrow()
                if (host.container.stateFlow.value.hostId != hostId ||
                    host.container.stateFlow.value.resolvedEndpoint != endpoint
                ) {
                    return@launch
                }
                val existing = credentialVault.sunshineIdentity(hostId)
                val identity = existing ?: sunshineGenerateClientIdentity(displayName)
                val paired = sunshinePairClient(address, pin, identity)
                if (host.container.stateFlow.value.hostId != hostId ||
                    host.container.stateFlow.value.resolvedEndpoint != endpoint
                ) {
                    return@launch
                }
                credentialVault.saveSunshineIdentity(hostId, displayName, paired)
                if (host.container.stateFlow.value.hostId != hostId ||
                    host.container.stateFlow.value.resolvedEndpoint != endpoint ||
                    pairingSequence != sequence
                ) {
                    return@launch
                }
                host.intent {
                    if (state.hostId == hostId && state.resolvedEndpoint == endpoint && pairingSequence == sequence) {
                        reduce {
                            state.copy(
                                sunshineServerInfo = probe,
                                sunshineIdentityAvailable = true,
                                sunshineErrorMessage = null,
                                sunshinePairingPin = null,
                            )
                        }
                    }
                }
                if (host.container.stateFlow.value.sunshineVideoEnabled &&
                    companionSessionProvider() &&
                    pairingSequence == sequence &&
                    host.container.stateFlow.value.hostId == hostId &&
                    host.container.stateFlow.value.resolvedEndpoint == endpoint
                ) {
                    // The initial connect may have attempted before credentials existed.
                    autoStartSession = null
                    startStream(autoStart = true)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                host.intent {
                    if (state.hostId == hostId &&
                        pairingSequence == sequence
                    ) {
                        reduce {
                            state.copy(
                                sunshineErrorMessage =
                                error.message ?: "Sunshine pairing failed.",
                                sunshinePairingPin = null,
                            )
                        }
                    }
                }
            } finally {
                host.intent {
                    if (state.hostId == hostId && pairingSequence == sequence) {
                        reduce { state.copy(sunshinePairing = false) }
                        pairingJob = null
                    }
                }
            }
        }
    }

    fun cancelSunshinePairing() {
        // Bump the sequence so a stale success/error/finally intent from the
        // cancelled job cannot touch pairing state, then clear both flags in a
        // single reduce — no spinner-without-PIN window.
        pairingSequence++
        pairingJob?.cancel()
        pairingJob = null
        host.intent {
            reduce { state.copy(sunshinePairing = false, sunshinePairingPin = null) }
        }
    }

    fun setSunshineVideoEnabled(enabled: Boolean) {
        startGeneration++
        host.intent {
            reduce { state.copy(sunshineVideoEnabled = enabled) }
            if (enabled) {
                autoStartSession = null
                startStream(autoStart = true)
            } else {
                reduce { state.copy(sunshineSelectedCodec = null) }
                streamController.stop()
            }
        }
    }

    fun startSunshineStream() = startStream(autoStart = false)

    fun startStream(autoStart: Boolean) = host.intent {
        if (!state.sunshineVideoEnabled || (autoStart && !companionSessionProvider())) return@intent
        val hostId = state.hostId
        val endpoint = state.resolvedEndpoint
        val address = sunshineHost(state.resolvedEndpoint)
        val sessionKey = "$hostId|$endpoint"
        val phase = streamController.state.value.phase
        if (phase == SunshineStreamPhase.WAITING_FOR_SURFACE ||
            phase == SunshineStreamPhase.CONNECTING ||
            phase == SunshineStreamPhase.STREAMING
        ) {
            return@intent
        }
        if (autoStart) {
            if (!state.sunshineVideoEnabled || autoStartSession == sessionKey) return@intent
            // Mark before the network probe so duplicate queued intents cannot race it.
            autoStartSession = sessionKey
        }
        if (address == null) {
            reduce {
                state.copy(
                    sunshineSelectedCodec = null,
                    sunshineErrorMessage = "This connection has no direct Sunshine address yet.",
                )
            }
            return@intent
        }
        val generation = ++startGeneration
        val identity = credentialVault.sunshineIdentity(state.hostId)
        if (startGeneration != generation || state.hostId != hostId || state.resolvedEndpoint != endpoint) return@intent
        if (identity.isNullOrBlank()) {
            reduce {
                state.copy(
                    sunshineSelectedCodec = null,
                    sunshineErrorMessage = "Pair Sunshine before starting screen sharing.",
                )
            }
            return@intent
        }
        val probe = probeHost(address).getOrElse { error ->
            reduce {
                if (startGeneration == generation &&
                    state.hostId == hostId &&
                    state.resolvedEndpoint == endpoint
                ) {
                    state.copy(
                        sunshineSelectedCodec = null,
                        sunshineErrorMessage = error.message ?: "Sunshine could not be reached.",
                    )
                } else {
                    state
                }
            }
            return@intent
        }
        if (startGeneration != generation || state.hostId != hostId || state.resolvedEndpoint != endpoint) return@intent
        if (autoStart && (!state.sunshineVideoEnabled || autoStartSession != sessionKey)) return@intent
        val codec = sunshinePreferredCodec(
            probe.serverCodecModeSupport,
            // The stream controller performs the platform decoder check before
            // opening the connection; keep this set limited to codecs exposed
            // by the current client decoder ladder.
            sunshineAvailableCodecs(),
        )
        if (codec == null) {
            reduce {
                state.copy(
                    sunshineServerInfo = probe,
                    sunshineIdentityAvailable = true,
                    sunshineSelectedCodec = null,
                    sunshineErrorMessage = "This Sunshine host has no codec supported by this device (AV1, HEVC, or H264).",
                )
            }
            return@intent
        }
        reduce {
            state.copy(
                sunshineServerInfo = probe,
                sunshineIdentityAvailable = true,
                sunshineSelectedCodec = codec.toVideoCodec(),
                sunshineErrorMessage = null,
            )
        }
        streamController.start(
            buildSunshineStreamRequest(
                profile = streamQualityProvider(),
                host = address,
                identityJson = identity,
                codec = codec,
            ),
        )
    }

    fun stopSunshineStream() {
        startGeneration++
        host.intent {
            reduce { state.copy(sunshineSelectedCodec = null) }
            // Remember whether a stream was actually live so the foreground
            // resume can restart exactly what backgrounding stopped.
            wasLiveOnBackground =
                when (streamController.state.value.phase) {
                    SunshineStreamPhase.WAITING_FOR_SURFACE,
                    SunshineStreamPhase.CONNECTING,
                    SunshineStreamPhase.STREAMING,
                    -> true

                    else -> false
                }
            streamController.stop()
        }
    }

    /** Resume once after app foregrounding; a failed stream gets one explicit lifecycle retry. */
    fun resumeSunshineStream() {
        if (!host.container.stateFlow.value.sunshineVideoEnabled) return
        val resumeWasLive = wasLiveOnBackground
        wasLiveOnBackground = false
        autoStartSession = null
        startGeneration++
        if (resumeWasLive) {
            // The stop came from ObserveAppBackground: take the manual path so a
            // live non-companion stream resumes past the companion-only autostart gate.
            startStream(autoStart = false)
        } else {
            startStream(autoStart = true)
        }
    }

    /** Saves the current decoded Sunshine surface without capturing app chrome. */
    fun takeSunshineScreenshot(copyToClipboard: Boolean = false) = host.intent {
        if (state.connectionStatus != ConnectionStatus.CONNECTED ||
            state.screenshotBusy ||
            streamController.state.value.phase != SunshineStreamPhase.STREAMING
        ) {
            return@intent
        }
        reduce { state.copy(screenshotBusy = true) }
        val result = try {
            streamController.captureScreenshot()?.let { frame ->
                if (copyToClipboard) {
                    if (copyScreenshotPng(frame.width, frame.height, frame.rgba, frame.stride)) "copied" else null
                } else {
                    saveScreenshotPng(frame.width, frame.height, frame.rgba, frame.stride)
                }
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Throwable) {
            null
        }
        reduce { state.copy(screenshotBusy = false) }
        postSideEffect(
            SessionSideEffect.ShowToast(
                when {
                    result == "copied" -> "Screenshot copied"
                    result is String && result.startsWith("content://") -> "Screenshot saved to Pictures/Lumina"
                    result is String -> "Saved screenshot to $result"
                    else -> "Live screenshot is unavailable"
                },
            ),
        )
    }

    /** Probes a Sunshine host; shared by the pairing ladder, stream start, and the VM's connect routing. */
    suspend fun probeHost(address: String): Result<SunshineServerInfo> {
        val probe = SunshineProbe()
        return try {
            probe.probe(SunshineEndpoint(address))
        } finally {
            probe.close()
        }
    }
}

private fun sunshineHost(endpoint: String?): String? {
    val value = endpoint?.trim()?.removePrefix("https://")?.removePrefix("http://")?.substringBefore('/') ?: return null
    if (value.isBlank()) return null
    if (value.startsWith('[')) return value.substringBefore(']').removePrefix("[").takeIf { it.isNotBlank() }
    return if (value.count { it == ':' } == 1) value.substringBefore(':') else value
}

/**
 * Carries the session's resolved quality profile into the stream request
 * (RVW-C) instead of falling back to SunshineStreamRequest's 720p/30fps
 * defaults: resolution, fps, and bitrate come from the configured profile.
 */
internal fun buildSunshineStreamRequest(
    profile: StreamQualityProfile,
    host: String,
    identityJson: String,
    codec: String,
): SunshineStreamRequest = SunshineStreamRequest(
    host = host,
    identityJson = identityJson,
    codec = codec,
    width = profile.resolution.width,
    height = profile.resolution.height,
    fps = profile.targetFps,
    bitrateKbps = profile.targetBitrateKbps,
)

private fun String.toVideoCodec(): VideoCodec? = when (lowercase()) {
    "av1" -> VideoCodec.AV1
    "vp9" -> VideoCodec.VP9
    "vp8" -> VideoCodec.VP8
    "hevc", "h265" -> VideoCodec.H265
    "h264" -> VideoCodec.H264
    else -> null
}
