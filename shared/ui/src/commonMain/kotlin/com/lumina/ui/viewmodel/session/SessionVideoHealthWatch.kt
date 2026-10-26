package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.engine.protocol.HostIdleObservation
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.time.TimeSource

/**
 * Live video-health side-channel, mirroring the frame flow: health flips are
 * low-frequency but must never queue behind Orbit intents, and the chrome
 * that renders them must not wait on a session-state reduce. Carries
 * the merged state of every wanted video path (native stream, enabled
 * live Sunshine stream) per [videoHealthDecision]; only
 * [VideoHealth.Interrupted] renders a card ("Video interrupted" +
 * Retry). [VideoHealth.Unavailable] defers to the existing honest
 * connection/video-off/FAILED states, and
 * [VideoHealth.IdleButHealthy] does not render an interruption card — an
 * unchanged desktop is normal, not an alarm.
 */
internal class SessionVideoHealthWatch(
    private val runtime: SessionRuntime,
    private val sunshineStreamController: SunshineStreamController,
    private val sessionState: () -> SessionUiState,
) {
    private val healthSink = MutableStateFlow(VideoHealth.Unavailable)
    val health: StateFlow<VideoHealth> = healthSink.asStateFlow()

    /** Last decoded-frame arrival on the NATIVE path, monotonic ms; written from engine-observer threads. */
    @Volatile
    private var lastNativeFrameAtMs = 0L

    /**
     * Last host idle-healthy heartbeat receipt, monotonic ms — stamped per
     * EVENT by the idle-observation collector: consecutive heartbeats on a
     * static desktop are IDENTICAL metrics values that the metrics StateFlow
     * suppresses, so the engine records each heartbeat on a dedicated
     * never-conflated flow and only that path refreshes this clock.
     */
    @Volatile
    private var lastCaptureIdleHealthyAtMs = 0L

    /** Native-path start (grace origin), monotonic ms; 0 while no path is armed. */
    @Volatile
    private var nativePathStartedAtMs = 0L

    /** Last Sunshine decoded-frames bump, monotonic ms — Sunshine's own signal only. */
    @Volatile
    private var lastSunshineFrameAtMs = 0L

    /** Sunshine-path start (grace origin), re-armed on every phase transition. */
    @Volatile
    private var sunshinePathStartedAtMs = 0L

    /**
     * Monotonic clock for the health watcher, one origin for the VM's lifetime.
     * A var so tests can drive it; production never replaces it.
     */
    private val clockOrigin = TimeSource.Monotonic.markNow()
    var nowMs: () -> Long = { clockOrigin.elapsedNow().inWholeMilliseconds }

    /**
     * Engine session generation and selected display the armed native path
     * last based its evidence on. When either changes, the previous
     * session/display's frames and idle heartbeats say nothing about the
     * picture now being watched, so the observations void and the Starting
     * grace re-arms. Written only by the watcher coroutine.
     */
    private var watchEngineGeneration = -1L
    private var watchDisplayIndex = -1

    /** Sunshine phases in which video was wanted and a stream is live or starting: only these are health-relevant. */
    private val sunshineVideoLivePhases =
        setOf(
            SunshineStreamPhase.WAITING_FOR_SURFACE,
            SunshineStreamPhase.CONNECTING,
            SunshineStreamPhase.STREAMING,
        )

    /**
     * Clears the native-path clocks and resets the side-channel. Used
     * wherever a native video path (re)starts ([armNow] = true — arms the
     * Starting grace) and wherever the session tears a path down, so a
     * stale state never outlives its stream.
     */
    fun reset(armNow: Boolean) {
        nativePathStartedAtMs = if (armNow) nowMs() else 0L
        lastNativeFrameAtMs = 0L
        lastCaptureIdleHealthyAtMs = 0L
        healthSink.value = if (armNow) VideoHealth.Starting else VideoHealth.Unavailable
    }

    /** Native video was switched back on: restart its grace without touching the published health. */
    fun rearmNativePath() {
        nativePathStartedAtMs = nowMs()
        lastNativeFrameAtMs = 0L
        lastCaptureIdleHealthyAtMs = 0L
    }

    /** A decoded picture arrived on the native path. */
    fun noteNativeFrame() {
        lastNativeFrameAtMs = nowMs()
    }

    /**
     * One stamp per EVENT: every heartbeat refreshes the idle-healthy clock,
     * identical metrics values or not. Only the engine's CURRENT session
     * generation may refresh it — a heartbeat that raced a session
     * replacement (stale generation) speaks for a stream this viewer replaced.
     */
    fun noteHostIdle(observation: HostIdleObservation) {
        val currentEngine = runtime.engine
        if (currentEngine != null && currentEngine.sessionGeneration == observation.sessionGeneration) {
            lastCaptureIdleHealthyAtMs = nowMs()
        }
    }

    /**
     * Watcher-tick guard for requirement "observations reset when the
     * session or display generation changes": while a native path is armed,
     * a moved engine session token (a replaced session under the same
     * engine) or a changed display selection voids the old path's frame and
     * idle-healthy evidence and re-arms the Starting grace — an old
     * session's heartbeats must not refresh a replacement session's
     * health. The first tick after an arm merely learns the baseline; a
     * disarmed watch forgets it.
     */
    private fun maybeVoidNativeObservationsForGenerationChange(state: SessionUiState) {
        if (nativePathStartedAtMs <= 0L) {
            watchEngineGeneration = -1L
            watchDisplayIndex = -1
            return
        }
        val engineGeneration = runtime.engine?.sessionGeneration ?: -1L
        val displayIndex = state.display.selectedDisplayIndex
        if (watchEngineGeneration == -1L || watchDisplayIndex == -1) {
            watchEngineGeneration = engineGeneration
            watchDisplayIndex = displayIndex
            return
        }
        if (engineGeneration != watchEngineGeneration || displayIndex != watchDisplayIndex) {
            watchEngineGeneration = engineGeneration
            watchDisplayIndex = displayIndex
            nativePathStartedAtMs = nowMs()
            lastNativeFrameAtMs = 0L
            lastCaptureIdleHealthyAtMs = 0L
            healthSink.value = VideoHealth.Starting
        }
    }

    fun start(scope: CoroutineScope) {
        scope.launch {
            // The Sunshine controller's own state is the ONLY signal source
            // for the Sunshine path's health: a decoded-frames bump is a
            // frame arrival, and a phase change restarts that path's grace
            // clock (a fresh connect attempt is not an interruption, no
            // matter how long the previous one sat). Nothing from the
            // session's companion connection — connection state, metrics,
            // input activity — is ever written here.
            var lastPhase = sunshineStreamController.state.value.phase
            var lastDecoded = -1L
            sunshineStreamController.state.collect { stream ->
                if (stream.phase != lastPhase) {
                    lastPhase = stream.phase
                    sunshinePathStartedAtMs = nowMs()
                    lastSunshineFrameAtMs = 0L
                }
                if (stream.decodedFrames != lastDecoded) {
                    lastDecoded = stream.decodedFrames
                    lastSunshineFrameAtMs = nowMs()
                }
            }
        }
        scope.launch {
            // Health watcher: one state read per tick, no Orbit traffic;
            // only a health CHANGE ever escapes. The plain reads of engine/
            // companionSession are fine to glimpse one tick late — the
            // watcher only arms on them, it never mutates. NOTE the
            // isolation: the Sunshine path is evaluated purely from its own
            // phase/decode clocks; the session connection gates only the
            // NATIVE path. Companion activity (metrics, input, snapshots)
            // is not an input to any path.
            while (true) {
                delay(VIDEO_HEALTH_WATCH_TICK_MS)
                val state = sessionState()
                maybeVoidNativeObservationsForGenerationChange(state)
                val connected = state.connection.connectionStatus == ConnectionStatus.CONNECTED
                val nativeVideoWanted = connected && !runtime.companionSession && state.video.nativeVideoEnabled && runtime.engine != null
                val sunshineVideoWanted =
                    state.video.sunshineVideoEnabled &&
                        sunshineStreamController.state.value.phase in sunshineVideoLivePhases
                val nowMs = nowMs()
                val paths = buildList {
                    if (nativeVideoWanted) {
                        add(
                            videoHealthDecision(
                                connected = connected,
                                videoWanted = true,
                                lastFramePresentedAtMs = lastNativeFrameAtMs,
                                lastCaptureIdleHealthyAtMs = lastCaptureIdleHealthyAtMs,
                                videoPathStartedAtMs = nativePathStartedAtMs,
                                nowMs = nowMs,
                            ),
                        )
                    }
                    if (sunshineVideoWanted) {
                        add(
                            sunshineVideoHealth(
                                sunshineVideoWanted = true,
                                lastFramePresentedAtMs = lastSunshineFrameAtMs,
                                sunshinePathStartedAtMs = sunshinePathStartedAtMs,
                                nowMs = nowMs,
                            ),
                        )
                    }
                }
                val health = mergedVideoHealth(paths)
                if (healthSink.value != health) healthSink.value = health
            }
        }
    }
}
