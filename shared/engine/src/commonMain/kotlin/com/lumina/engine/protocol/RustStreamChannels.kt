package com.lumina.engine.protocol

import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.rust.RustStreamMetrics
import com.lumina.engine.rust.RustVideoFrame
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow

/** Shared video/metrics/clipboard flows for Rust-backed protocol engines. */
internal class RustStreamChannels(
    val videoFrames: MutableSharedFlow<VideoFrame> = MutableSharedFlow(extraBufferCapacity = 2),
    val metrics: MutableStateFlow<StreamMetrics> = MutableStateFlow(StreamMetrics()),
    val clipboard: MutableSharedFlow<ClipboardPayload> = MutableSharedFlow(extraBufferCapacity = 4),
) {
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

    fun emitFrame(frame: RustVideoFrame) {
        videoFrames.tryEmit(
            VideoFrame(
                width = frame.width,
                height = frame.height,
                timestampUs = frame.timestampUs,
                data = frame.data,
                stride = frame.stride,
            ),
        )
    }

    fun emitMetrics(rustMetrics: RustStreamMetrics) {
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
    }
}
