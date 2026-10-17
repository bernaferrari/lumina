package com.lumina.engine.protocol

import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.quality.QualityLock
import com.lumina.engine.rust.RustStreamMetrics
import com.lumina.engine.rust.RustVideoFrame
import com.lumina.engine.rust.VideoFrameKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.time.TimeSource

/**
 * Shared video/metrics/clipboard flows for Rust-backed protocol engines.
 * Public so viewer-side tests can drive the real emission path.
 */
class RustStreamChannels(
    // Decoded notices may be coalesced; encoded reference frames must not be.
    // A late UI subscriber can show a static desktop immediately, and a slow
    // subscriber gets the notice matching the native latest-frame store.
    val videoFrames: MutableSharedFlow<VideoFrame> = MutableSharedFlow(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST),
    val metrics: MutableStateFlow<StreamMetrics> = MutableStateFlow(StreamMetrics()),
    val clipboard: MutableSharedFlow<ClipboardPayload> = MutableSharedFlow(extraBufferCapacity = 4),
    /**
     * Host idle-but-healthy heartbeats, one event per heartbeat. The
     * metrics StateFlow above suppresses equal values — and consecutive
     * heartbeats on a static desktop ARE equal (all-zero measurements plus
     * the statement flag) — so receipt is recorded here, where every
     * emission is delivered and never conflated.
     */
    val idleObservations: MutableSharedFlow<HostIdleObservation> =
        MutableSharedFlow(extraBufferCapacity = IDLE_OBSERVATION_BUFFER_CAPACITY),
) {
    private val idleObservationLock = QualityLock()
    private var idleObservationSequence = 0L
    private val idleObservationClockOrigin = TimeSource.Monotonic.markNow()

    private val frameLock = QualityLock()
    private var decodedGeometry: Triple<Long, Int, Int>? = null

    @OptIn(ExperimentalCoroutinesApi::class) // resetReplayCache
    fun clearVideoFrames() = frameLock.withLock {
        decodedGeometry = null
        videoFrames.resetReplayCache()
    }

    fun emitClipboardText(text: String) {
        clipboard.tryEmit(ClipboardPayload(text = text))
    }

    fun emitClipboardImage(mimeType: String, data: ByteArray) {
        clipboard.tryEmit(
            ClipboardPayload(
                imageBytes = data,
                imageMimeType = mimeType,
            ),
        )
    }

    fun emitFrame(frame: RustVideoFrame) = frameLock.withLock {
        val geometry = Triple(frame.nativeSessionGeneration, frame.width, frame.height)
        if (frame.kind == VideoFrameKind.SurfaceConfiguration && decodedGeometry == geometry) return@withLock
        decodedGeometry = if (frame.kind == VideoFrameKind.DecodedPicture) geometry else null
        videoFrames.tryEmit(
            VideoFrame(
                width = frame.width,
                height = frame.height,
                timestampUs = frame.timestampUs,
                data = frame.data,
                stride = frame.stride,
                nativeSessionGeneration = frame.nativeSessionGeneration,
                kind = frame.kind,
            ),
        )
    }

    fun emitMetrics(rustMetrics: RustStreamMetrics, sessionGeneration: Long) {
        metrics.value =
            StreamMetrics(
                latencyMs = rustMetrics.latencyMs,
                fps = rustMetrics.fps,
                bitrateKbps = rustMetrics.bitrateKbps,
                packetLoss = rustMetrics.packetLoss,
                jitterMs = rustMetrics.jitterMs,
                deliveredFps = rustMetrics.deliveredFps,
                decodedFps = rustMetrics.decodedFps,
                presentedFps = rustMetrics.presentedFps,
                frameAgeMs = rustMetrics.frameAgeMs,
                queueDepth = rustMetrics.queueDepth,
                queueCapacity = rustMetrics.queueCapacity,
                backpressureMs = rustMetrics.backpressureMs,
                backpressureEvents = rustMetrics.backpressureEvents,
                desktopIdleHealthy = rustMetrics.desktopIdleHealthy,
            )
        if (rustMetrics.desktopIdleHealthy) {
            // The receipt event, stamped before the equal-value StateFlow
            // above can swallow the next identical heartbeat.
            idleObservations.tryEmit(
                HostIdleObservation(
                    sequence = idleObservationLock.withLock { ++idleObservationSequence },
                    receivedAtMs = idleObservationClockOrigin.elapsedNow().inWholeMilliseconds,
                    sessionGeneration = sessionGeneration,
                ),
            )
        }
    }

    companion object {
        /**
         * The host relays the statement roughly every 2 s; 16 buffered
         * events tolerate a briefly stalled collector without dropping
         * heartbeats.
         */
        const val IDLE_OBSERVATION_BUFFER_CAPACITY = 16
    }
}
