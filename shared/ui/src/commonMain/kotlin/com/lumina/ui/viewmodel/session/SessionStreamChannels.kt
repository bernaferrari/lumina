package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.ViewportPreset
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.viewmodel.SessionFramePublication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt

/**
 * High-frequency side-channels that bypass the Orbit intent queue and the
 * session state entirely.
 *
 * Decoded video frames (up to 60fps) are emitted on [frames], so a new frame
 * never recomposes the toolbar/status/input handlers — only
 * `RemoteDesktopCanvas` observes this flow. Keeping frames off the Orbit queue
 * also stops frame decoding from contending with input intents, which are
 * serialized through that queue.
 */
internal class SessionStreamChannels {
    val framePublication = SessionFramePublication()

    private val frameSink = MutableStateFlow<VideoFrame?>(null)
    val frames: StateFlow<VideoFrame?> = frameSink.asStateFlow()

    private val remoteCursorSink = MutableStateFlow<RemoteCursor?>(null)
    val remoteCursor: StateFlow<RemoteCursor?> = remoteCursorSink.asStateFlow()

    /**
     * High-frequency collaborator-cursor side-channel, mirroring [frames].
     * Cursor moves arrive at pointer frequency; routing them through the Orbit
     * intent queue recomposed the whole session screen for a paint that only
     * [com.lumina.ui.components.session.RemoteDesktopCanvas] performs. The canvas
     * reads this flow inside its draw phase, so a cursor update invalidates the
     * draw scope alone. The media slice's collaborator cursors have no other
     * reader and are intentionally left at their default.
     */
    private val collaboratorCursorSink = MutableStateFlow<List<CollaboratorCursor>>(emptyList())
    val collaboratorCursors: StateFlow<List<CollaboratorCursor>> = collaboratorCursorSink.asStateFlow()

    /** Cursor bookkeeping shared by the engine's cursor and participant collectors. */
    private val collaboratorCursorLock = Mutex()
    private val collaboratorCursorsById = HashMap<String, CollaboratorCursor>()

    /**
     * Metrics side-channel. Every metrics tick lands here without an Orbit
     * reduce; the performance slice's metrics are mirrored only when a value
     * their consumers render actually changes (see [metricsRenderKey]).
     */
    private val metricsSink = MutableStateFlow(StreamMetrics())
    val metrics: StateFlow<StreamMetrics> = metricsSink.asStateFlow()

    /** Last metrics projection already mirrored into the performance slice. */
    @Volatile
    private var lastMetricsRenderKey: MetricsRenderKey? = null

    /** Last viewport presets/preset delivered with a frame, used to skip no-op reduces. */
    @Volatile
    private var lastFramePresets: List<ViewportPreset>? = null

    @Volatile
    private var lastFrameViewport: ViewportPreset? = null

    /**
     * Projection of [StreamMetrics] at the precision its session-state
     * consumers render: the developer metrics panel shows Int-rounded
     * latency/fps/bitrate and the delivered/decoded/presented/frame-age lines,
     * and session diagnostics buckets frame age by whole milliseconds.
     * Sub-integer churn below those precisions re-renders nothing, so it must
     * not run the Orbit reduce pipeline either.
     */
    private data class MetricsRenderKey(
        val latencyMs: Int,
        val fps: Int,
        val bitrateKbps: Int,
        val deliveredFps: Int,
        val decodedFps: Int,
        val presentedFps: Int,
        val frameAgeMs: Int,
    )

    private fun metricsRenderKey(metrics: StreamMetrics) = MetricsRenderKey(
        latencyMs = metrics.latencyMs.roundToInt(),
        fps = metrics.fps.roundToInt(),
        bitrateKbps = metrics.bitrateKbps.roundToInt(),
        deliveredFps = metrics.deliveredFps.roundToInt(),
        decodedFps = metrics.decodedFps.roundToInt(),
        presentedFps = metrics.presentedFps.roundToInt(),
        frameAgeMs = metrics.frameAgeMs.roundToInt(),
    )

    /** Publishes [metrics]; true when a value the session state renders changed and must be mirrored. */
    fun publishMetrics(metrics: StreamMetrics): Boolean {
        metricsSink.value = metrics
        val renderKey = metricsRenderKey(metrics)
        if (renderKey == lastMetricsRenderKey) return false
        lastMetricsRenderKey = renderKey
        return true
    }

    val currentFrame: VideoFrame? get() = frameSink.value

    /**
     * Publishes [frame] inside the caller's publication lease. Returns whether the
     * stream's viewport presets changed with it.
     */
    fun publishFrame(frame: VideoFrame, presets: List<ViewportPreset>, resolved: ViewportPreset): Boolean {
        frameSink.value = frame
        val presetsChanged = presets != lastFramePresets || resolved != lastFrameViewport
        if (presetsChanged) {
            lastFramePresets = presets
            lastFrameViewport = resolved
        }
        return presetsChanged
    }

    fun publishRemoteCursor(cursor: RemoteCursor?) {
        remoteCursorSink.value = cursor
    }

    suspend fun publishCollaboratorCursor(cursor: CollaboratorCursor) {
        val snapshot = collaboratorCursorLock.withLock {
            if (cursor.active) {
                collaboratorCursorsById[cursor.participantId] = cursor
            } else {
                collaboratorCursorsById.remove(cursor.participantId)
            }
            collaboratorCursorsById.values.toList()
        }
        collaboratorCursorSink.value = snapshot
    }

    suspend fun clearCollaboratorCursors() {
        collaboratorCursorLock.withLock { collaboratorCursorsById.clear() }
        collaboratorCursorSink.value = emptyList()
    }

    /** Retires the current stream's picture, cursors and preset memory before a teardown or replacement. */
    suspend fun retireStream() {
        framePublication.retire { frameSink.value = null }
        clearCollaboratorCursors()
        lastFramePresets = null
        lastFrameViewport = null
    }
}
