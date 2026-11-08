package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.StreamQualityProfile
import com.lumina.domain.model.VideoCodec
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.sunshine.DEFAULT_SUNSHINE_PORT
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
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_live_screenshot_is_unavailable
import com.lumina.ui.res.msg_pair_sunshine_before_starting_screen_sharing
import com.lumina.ui.res.msg_pairing_with_sunshine_didn_t_finish
import com.lumina.ui.res.msg_saved_screenshot_to
import com.lumina.ui.res.msg_screenshot_copied
import com.lumina.ui.res.msg_screenshot_saved_to_pictures
import com.lumina.ui.res.msg_sunshine_could_not_be_reached
import com.lumina.ui.res.msg_this_connection_has_no_direct_sunshine
import com.lumina.ui.res.msg_this_sunshine_host_has_no_codec
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.sunshinePreferredCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.orbitmvi.orbit.OrbitContainerHost
import kotlin.concurrent.Volatile

/**
 * Sunshine pairing/probe/stream lifecycle, extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel] so the VM only orchestrates the
 * desktop connection. The VM remains the single Orbit source of truth for
 * [SessionUiState]; this orchestrator mutates the Sunshine slice of that state
 * through the shared [OrbitContainerHost] reference and owns the supersession
 * bookkeeping (pairing sequence, start generation, background liveness) that
 * stops stale async work from touching a newer session.
 */
internal class SunshineSessionOrchestrator(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val scope: CoroutineScope,
    private val credentialVault: CredentialVault,
    private val streamController: SunshineStreamController,
    private val companionSessionProvider: () -> Boolean,
    /** Resolves the session's StreamQualityProfile so stream starts carry the configured quality. */
    private val streamQualityProvider: suspend () -> StreamQualityProfile,
    private val startBackend: SunshineStartBackend = ControllerSunshineStartBackend(streamController),
    private val onStreamAuthenticated: suspend (String, String) -> Unit = { _, _ -> },
) {
    private var pairingJob: Job? = null
    private var historyJob: Job? = null
    private var pairingSequence = 0L

    /** Prevents a failed automatic start from being retried by recomposition. */
    private var autoStartSession: String? = null

    /** Whether a Sunshine stream was actually live when the app backgrounded; consumed by resume. */
    @Volatile
    private var wasLiveOnBackground = false

    @Volatile
    private var backgrounded = false
    private var backgroundSessionKey: String? = null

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
        historyJob?.cancel()
        pairingJob?.cancel()
        pairingJob = null
        autoStartSession = null
        startGeneration++
        wasLiveOnBackground = false
        backgrounded = false
        backgroundSessionKey = null
        startBackend.stop()
    }

    /** Composition teardown: cancels pairing and releases the stream controller. */
    fun close() {
        historyJob?.cancel()
        pairingJob?.cancel()
        startGeneration++
        wasLiveOnBackground = false
        backgrounded = false
        backgroundSessionKey = null
        streamController.close()
    }

    /** Probe Sunshine before pairing or starting; the preview never implies a live stream. */
    fun probeSunshine() = host.intent {
        val sunshineTarget = sunshineEndpoint(state.connection.resolvedEndpoint, sunshineAddress = state.connection.sunshineOnly)
        val hostId = state.connection.hostId
        val endpoint = state.connection.resolvedEndpoint
        if (sunshineTarget == null) {
            reduce {
                state.copy(
                    video = state.video.copy(
                        sunshineSelectedCodec = null,
                        sunshineErrorMessage = uiText(Res.string.msg_this_connection_has_no_direct_sunshine),
                    ),
                )
            }
            return@intent
        }
        probeHost(sunshineTarget).fold(
            onSuccess = { info ->
                val saved = credentialVault.sunshineIdentity(state.connection.hostId) != null
                reduce {
                    if (state.connection.hostId == hostId &&
                        state.connection.resolvedEndpoint == endpoint
                    ) {
                        state.copy(
                            video = state.video.copy(
                                sunshineServerInfo = info,
                                sunshineIdentityAvailable = saved,
                                sunshineSelectedCodec = null,
                                sunshineErrorMessage = null,
                            ),
                        )
                    } else {
                        state
                    }
                }
            },
            onFailure = { error ->
                reduce {
                    if (state.connection.hostId == hostId &&
                        state.connection.resolvedEndpoint == endpoint
                    ) {
                        state.copy(
                            video = state.video.copy(
                                sunshineSelectedCodec = null,
                                sunshineErrorMessage =
                                error.message?.let(::verbatim) ?: uiText(Res.string.msg_sunshine_could_not_be_reached),
                            ),
                        )
                    } else {
                        state
                    }
                }
            },
        )
    }

    /** Generates Lumina's PIN and immediately starts Sunshine's blocking pairing ladder. */
    fun beginSunshinePairing() = host.intent {
        val sunshineTarget = sunshineEndpoint(state.connection.resolvedEndpoint, sunshineAddress = state.connection.sunshineOnly)
        if (sunshineTarget == null) {
            reduce {
                state.copy(
                    video = state.video.copy(
                        sunshineSelectedCodec = null,
                        sunshineErrorMessage = uiText(Res.string.msg_this_connection_has_no_direct_sunshine),
                    ),
                )
            }
            return@intent
        }
        val hostId = state.connection.hostId
        val endpoint = state.connection.resolvedEndpoint
        // The name Sunshine lists this device under; the computer's own name would read backwards.
        val displayName = "Lumina"
        val pin = sunshineGeneratePairingPin()
        val sequence = ++pairingSequence
        reduce {
            state.copy(
                video = state.video.copy(
                    sunshinePairing = true,
                    sunshinePairingPin = pin,
                    sunshineSelectedCodec = null,
                    sunshineErrorMessage = null,
                ),
            )
        }
        pairingJob?.cancel()
        pairingJob = scope.launch {
            try {
                val probe = probeHost(sunshineTarget).getOrThrow()
                if (host.container.stateFlow.value.connection.hostId != hostId ||
                    host.container.stateFlow.value.connection.resolvedEndpoint != endpoint
                ) {
                    return@launch
                }
                val existing = credentialVault.sunshineIdentity(hostId)
                val identity = existing ?: sunshineGenerateClientIdentity(displayName)
                val paired = sunshinePairClient(sunshineTarget.address(), pin, identity)
                if (host.container.stateFlow.value.connection.hostId != hostId ||
                    host.container.stateFlow.value.connection.resolvedEndpoint != endpoint
                ) {
                    return@launch
                }
                credentialVault.saveSunshineIdentity(hostId, displayName, paired)
                if (host.container.stateFlow.value.connection.hostId != hostId ||
                    host.container.stateFlow.value.connection.resolvedEndpoint != endpoint ||
                    pairingSequence != sequence
                ) {
                    return@launch
                }
                host.intent {
                    if (state.connection.hostId == hostId && state.connection.resolvedEndpoint == endpoint && pairingSequence == sequence) {
                        reduce {
                            state.copy(
                                video = state.video.copy(
                                    sunshineServerInfo = probe,
                                    sunshineIdentityAvailable = true,
                                    sunshineErrorMessage = null,
                                    sunshinePairingPin = null,
                                ),
                            )
                        }
                    }
                }
                if (host.container.stateFlow.value.video.sunshineVideoEnabled &&
                    companionSessionProvider() &&
                    pairingSequence == sequence &&
                    host.container.stateFlow.value.connection.hostId == hostId &&
                    host.container.stateFlow.value.connection.resolvedEndpoint == endpoint
                ) {
                    // The initial connect may have attempted before credentials existed.
                    autoStartSession = null
                    startStream(autoStart = true)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                host.intent {
                    if (state.connection.hostId == hostId &&
                        pairingSequence == sequence
                    ) {
                        reduce {
                            state.copy(
                                video = state.video.copy(
                                    sunshineErrorMessage =
                                    error.message?.let(::verbatim) ?: uiText(Res.string.msg_pairing_with_sunshine_didn_t_finish),
                                    sunshinePairingPin = null,
                                ),
                            )
                        }
                    }
                }
            } finally {
                host.intent {
                    if (state.connection.hostId == hostId && pairingSequence == sequence) {
                        reduce {
                            state.copy(
                                video = state.video.copy(
                                    sunshinePairing = false,
                                ),
                            )
                        }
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
            reduce {
                state.copy(
                    video = state.video.copy(
                        sunshinePairing = false,
                        sunshinePairingPin = null,
                    ),
                )
            }
        }
    }

    /**
     * Video preference only. Turning video off stops the Sunshine stream —
     * video presentation and the Sunshine connection it rides — and nothing
     * else: the session's authenticated connection stays up, so desktop
     * controls and literal input (MSG_INPUT over that connection) keep working.
     * [stopForDisconnect] is the only path that ends the session itself;
     * video-off must never be booked as a disconnect.
     */
    fun setSunshineVideoEnabled(enabled: Boolean) {
        historyJob?.cancel()
        startGeneration++
        host.intent {
            reduce {
                state.copy(
                    video = state.video.copy(
                        sunshineVideoEnabled = enabled,
                    ),
                )
            }
            if (enabled) {
                autoStartSession = null
                startStream(autoStart = true)
            } else {
                reduce {
                    state.copy(
                        video = state.video.copy(
                            sunshineSelectedCodec = null,
                        ),
                    )
                }
                // Stops only the Sunshine stream; the session connection outlives it.
                startBackend.stop()
            }
        }
    }

    fun startSunshineStream() = startStream(autoStart = false)

    fun startStream(autoStart: Boolean) = host.intent {
        if (backgrounded ||
            state.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            !state.video.sunshineVideoEnabled ||
            (autoStart && !companionSessionProvider())
        ) {
            return@intent
        }
        val hostId = state.connection.hostId
        val endpoint = state.connection.resolvedEndpoint
        val sunshineTarget = sunshineEndpoint(state.connection.resolvedEndpoint, sunshineAddress = state.connection.sunshineOnly)
        val sessionKey = "$hostId|$endpoint"
        val phase = startBackend.phase
        if (autoStart &&
            (
                phase == SunshineStreamPhase.WAITING_FOR_SURFACE ||
                    phase == SunshineStreamPhase.CONNECTING ||
                    phase == SunshineStreamPhase.STREAMING
                )
        ) {
            return@intent
        }
        if (autoStart) {
            if (!state.video.sunshineVideoEnabled || autoStartSession == sessionKey) return@intent
            // Mark before the network probe so duplicate queued intents cannot race it.
            autoStartSession = sessionKey
        }
        if (sunshineTarget == null) {
            reduce {
                state.copy(
                    video = state.video.copy(
                        sunshineSelectedCodec = null,
                        sunshineErrorMessage = uiText(Res.string.msg_this_connection_has_no_direct_sunshine),
                    ),
                )
            }
            return@intent
        }
        val generation = ++startGeneration
        fun ownsStart() = startGeneration == generation &&
            !backgrounded &&
            state.connection.connectionStatus == ConnectionStatus.CONNECTED &&
            state.connection.hostId == hostId &&
            state.connection.resolvedEndpoint == endpoint
        val identity = credentialVault.sunshineIdentity(state.connection.hostId)
        if (!ownsStart()) return@intent
        if (identity.isNullOrBlank()) {
            reduce {
                state.copy(
                    video = state.video.copy(
                        sunshineSelectedCodec = null,
                        sunshineErrorMessage = uiText(Res.string.msg_pair_sunshine_before_starting_screen_sharing),
                    ),
                )
            }
            return@intent
        }
        val probe = probeHost(sunshineTarget).getOrElse { error ->
            reduce {
                if (ownsStart()) {
                    state.copy(
                        video = state.video.copy(
                            sunshineSelectedCodec = null,
                            sunshineErrorMessage = error.message?.let(::verbatim) ?: uiText(Res.string.msg_sunshine_could_not_be_reached),
                        ),
                    )
                } else {
                    state
                }
            }
            return@intent
        }
        if (!ownsStart()) return@intent
        if (autoStart && (!state.video.sunshineVideoEnabled || autoStartSession != sessionKey)) return@intent
        val codec = sunshinePreferredCodec(
            probe.serverCodecModeSupport,
            // The stream controller performs the platform decoder check before
            // opening the connection; keep this set limited to codecs exposed
            // by the current client decoder ladder.
            startBackend.codecs(),
        )
        if (codec == null) {
            reduce {
                state.copy(
                    video = state.video.copy(
                        sunshineServerInfo = probe,
                        sunshineIdentityAvailable = true,
                        sunshineSelectedCodec = null,
                        sunshineErrorMessage = uiText(Res.string.msg_this_sunshine_host_has_no_codec),
                    ),
                )
            }
            return@intent
        }
        reduce {
            state.copy(
                video = state.video.copy(
                    sunshineServerInfo = probe,
                    sunshineIdentityAvailable = true,
                    sunshineSelectedCodec = codec.toVideoCodec(),
                    sunshineErrorMessage = null,
                ),
            )
        }
        val quality = streamQualityProvider()
        currentCoroutineContext().ensureActive()
        if (!ownsStart() || !state.video.sunshineVideoEnabled) return@intent
        // Manual recovery replaces the stale native session even when its phase
        // still says STREAMING. Automatic composition starts remain idempotent.
        if (!autoStart) startBackend.stop()
        val previousStreamGeneration = streamController.state.value.sessionGeneration
        startBackend.start(
            buildSunshineStreamRequest(
                profile = quality,
                host = sunshineTarget.address(),
                identityJson = identity,
                codec = codec,
            ),
        )
        historyJob?.cancel()
        if (state.connection.sunshineOnly) {
            val displayName = state.connection.hostDisplayName
            historyJob = scope.launch {
                val started = streamController.state.first {
                    it.sessionGeneration != previousStreamGeneration &&
                        (it.phase == SunshineStreamPhase.STREAMING || it.phase == SunshineStreamPhase.FAILED)
                }
                val current = host.container.stateFlow.value.connection
                if (started.phase == SunshineStreamPhase.STREAMING &&
                    startGeneration == generation &&
                    current.hostId == hostId &&
                    current.resolvedEndpoint == endpoint
                ) {
                    try {
                        onStreamAuthenticated(hostId, displayName)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // History failure does not interrupt an authenticated live stream.
                    }
                }
            }
        }
    }

    /** Lifecycle pause is resumable; an explicit user stop is not. */
    fun stopSunshineStream(resumeOnForeground: Boolean = true) {
        historyJob?.cancel()
        if (resumeOnForeground && backgrounded) return
        val snapshot = host.container.stateFlow.value
        backgrounded = resumeOnForeground
        backgroundSessionKey = if (resumeOnForeground) "${snapshot.connection.hostId}|${snapshot.connection.resolvedEndpoint}" else null
        wasLiveOnBackground = resumeOnForeground &&
            startBackend.phase in setOf(
                SunshineStreamPhase.WAITING_FOR_SURFACE,
                SunshineStreamPhase.CONNECTING,
                SunshineStreamPhase.STREAMING,
            )
        val generation = ++startGeneration
        host.intent {
            if (startGeneration != generation ||
                state.connection.hostId != snapshot.connection.hostId ||
                state.connection.resolvedEndpoint != snapshot.connection.resolvedEndpoint
            ) {
                return@intent
            }
            reduce {
                state.copy(
                    video = state.video.copy(
                        sunshineSelectedCodec = null,
                    ),
                )
            }
            startBackend.stop()
        }
    }

    /** Resume once after app foregrounding; a failed stream gets one explicit lifecycle retry. */
    fun resumeSunshineStream() {
        if (!backgrounded) return
        backgrounded = false
        val snapshot = host.container.stateFlow.value
        val sessionKey = backgroundSessionKey
        backgroundSessionKey = null
        val resumeWasLive = wasLiveOnBackground
        wasLiveOnBackground = false
        if (!snapshot.video.sunshineVideoEnabled ||
            snapshot.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            sessionKey != "${snapshot.connection.hostId}|${snapshot.connection.resolvedEndpoint}"
        ) {
            return
        }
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
        if (state.connection.connectionStatus != ConnectionStatus.CONNECTED ||
            state.media.screenshotBusy ||
            streamController.state.value.phase != SunshineStreamPhase.STREAMING
        ) {
            return@intent
        }
        reduce {
            state.copy(
                media = state.media.copy(
                    screenshotBusy = true,
                ),
            )
        }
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
        reduce {
            state.copy(
                media = state.media.copy(
                    screenshotBusy = false,
                ),
            )
        }
        postSideEffect(
            SessionSideEffect.ShowToast(
                when {
                    result == "copied" -> uiText(Res.string.msg_screenshot_copied)
                    result is String && result.startsWith("content://") -> uiText(Res.string.msg_screenshot_saved_to_pictures)
                    result is String -> uiText(Res.string.msg_saved_screenshot_to, result)
                    else -> uiText(Res.string.msg_live_screenshot_is_unavailable)
                },
            ),
        )
    }

    /** Probes a Sunshine host; shared by the pairing ladder, stream start, and the VM's connect routing. */
    internal suspend fun probeHost(endpoint: SunshineEndpoint): Result<SunshineServerInfo> = try {
        val result = startBackend.probe(endpoint.probeEndpoint())
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    /** String overload for callers holding a pure Sunshine address (`host[:port]`). */
    internal suspend fun probeHost(address: String): Result<SunshineServerInfo> =
        sunshineEndpoint(address, sunshineAddress = true)?.let { probeHost(it) }
            ?: Result.failure(IllegalArgumentException("Not a valid Sunshine address"))
}

/**
 * A Sunshine address parsed once from the session's resolved endpoint: a plain
 * host plus the port when the endpoint carried one worth keeping. `port == null`
 * is Sunshine's standard base port — 47989 — which probe, pairing and the stream
 * request all fall back to on their own, so a bare host flows through exactly
 * as before (N-PORT).
 *
 * Port rule: a session whose endpoint belongs to the Lumina control connection
 * (default port 4433) must not hand that port to Sunshine, so only Sunshine's
 * own base port survives there; a `sunshine://` address IS a Sunshine endpoint,
 * so any explicit port it carries is kept as its base port. Derived ports
 * people copy from Sunshine's URLs (HTTPS 47984, web 47990, RTSP 48010) are
 * dropped the same way [plainSunshineCandidate] drops them — the base port is
 * what addresses a Sunshine host.
 */
internal data class SunshineEndpoint(val host: String, val port: Int?) {
    /** The `host[:port]` form every Sunshine call site takes; an IPv6 host is bracketed when a port is present. */
    fun address(): String = when {
        port == null -> host
        host.contains(':') -> "[$host]:$port"
        else -> "$host:$port"
    }

    /** The probe's endpoint: host plus the standard base port when none was carried. */
    fun probeEndpoint(): com.lumina.engine.sunshine.SunshineEndpoint =
        com.lumina.engine.sunshine.SunshineEndpoint(host, port ?: DEFAULT_SUNSHINE_PORT)
}

/**
 * Parses the session's resolved endpoint into a [SunshineEndpoint]. Accepts the
 * same shapes the old port-stripping helper did — scheme prefixes, a trailing
 * path, bracketed or bare IPv6 — but keeps the port according to the rule in
 * [SunshineEndpoint]'s docs. Returns null when nothing direct remains.
 */
internal fun sunshineEndpoint(resolvedEndpoint: String?, sunshineAddress: Boolean): SunshineEndpoint? {
    val value = resolvedEndpoint?.trim()?.removePrefix("https://")?.removePrefix("http://")?.substringBefore('/') ?: return null
    if (value.isBlank()) return null
    fun kept(port: Int?): Int? = port?.takeIf { sunshineAddress || it == DEFAULT_SUNSHINE_PORT }
    if (value.startsWith('[')) {
        val host = value.substringBefore(']').removePrefix("[").takeIf { it.isNotBlank() } ?: return null
        val port = value.substringAfter(']', "").takeIf { it.startsWith(':') }?.substring(1)?.toIntOrNull()?.takeIf { it in 1..65535 }
        return SunshineEndpoint(host, kept(port))
    }
    val colons = value.count { it == ':' }
    if (colons > 1) {
        // An unbracketed IPv6 literal has no unambiguous port separator; it passes through whole.
        return SunshineEndpoint(value, null)
    }
    val host = value.substringBefore(':')
    if (host.isBlank()) return null
    val port = if (colons == 1) value.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 } else null
    return SunshineEndpoint(host, kept(port))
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

/** Native start boundary; permits lifecycle tests without opening a host stream. */
internal interface SunshineStartBackend {
    val phase: SunshineStreamPhase
    fun codecs(): Set<String>
    suspend fun probe(endpoint: com.lumina.engine.sunshine.SunshineEndpoint): Result<SunshineServerInfo>
    fun start(request: SunshineStreamRequest)
    fun stop()
}

private class ControllerSunshineStartBackend(private val controller: SunshineStreamController) : SunshineStartBackend {
    override val phase get() = controller.state.value.phase
    override fun codecs() = sunshineAvailableCodecs()
    override suspend fun probe(endpoint: com.lumina.engine.sunshine.SunshineEndpoint): Result<SunshineServerInfo> {
        val probe = SunshineProbe()
        return try {
            probe.probe(endpoint)
        } finally {
            probe.close()
        }
    }
    override fun start(request: SunshineStreamRequest) = controller.start(request)
    override fun stop() = controller.stop()
}
