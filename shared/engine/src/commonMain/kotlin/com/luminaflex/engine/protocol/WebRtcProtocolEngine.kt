package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.engine.rust.RustStreamMetrics
import com.luminaflex.engine.rust.RustVideoFrame
import com.luminaflex.engine.rust.sendTextInput
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** WebRTC data-channel fallback — Rust [lumina-transport::webrtc] + relay signaling. */
class WebRtcProtocolEngine(
    private val bridge: RustEngineBridge,
) : ProtocolEngine {

    override val transport: TransportType = TransportType.WEBRTC
    override var isConnected: Boolean = false
        private set

    private val _videoFrames = MutableSharedFlow<VideoFrame>(extraBufferCapacity = 2)
    private val _metrics = MutableStateFlow(StreamMetrics())
    private val _clipboard = MutableSharedFlow<String>(extraBufferCapacity = 4)
    private val _displays = MutableStateFlow(
        listOf(
            RemoteDisplay(
                index = 0,
                width = 1920,
                height = 1080,
                name = "WebRTC Session",
                primary = true,
            ),
        ),
    )

    override fun observeVideoFrames(): Flow<VideoFrame> = _videoFrames.asSharedFlow()
    override fun observeMetrics(): Flow<StreamMetrics> = _metrics.asStateFlow()
    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()
    override fun observeClipboard(): Flow<String> = _clipboard.asSharedFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runCatching {
        val signalingUrl = session.relayEndpoint
            ?: error("WebRTC requires a relay signaling endpoint")
        val certPath = session.certPath?.let(::resolveHostCertPath)
            ?: resolveHostCertPath("host-cert.der")
        bridge.webrtcConnect(
            signalingUrl = signalingUrl,
            sessionId = session.sessionId,
            certPath = certPath,
            stunUrl = null,
        )
        isConnected = true

        bridge.startWebrtcFramePump(
            frameCallback = { frame -> emitFrame(frame) },
            metricsCallback = { metrics -> emitMetrics(metrics) },
        )
        bridge.startWebrtcControlPump { text -> _clipboard.tryEmit(text) }
    }

    override suspend fun disconnect(): Result<Unit> = runCatching {
        bridge.webrtcDisconnect()
        isConnected = false
    }

    override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = runCatching {
        check(isConnected) { "WebRTC not connected" }
        bridge.webrtcSendInput(bridge.serializeInput(event))
    }

    override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = runCatching {
        val text = data.text?.trim().orEmpty()
        if (text.isNotEmpty()) {
            bridge.sendClipboard(text)
        }
    }

    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
        Result.failure(
            UnsupportedOperationException("WebRTC file transfer uses the Lumina QUIC side channel."),
        )

    override suspend fun startAudio(): Result<Unit> = Result.success(Unit)
    override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)
    override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)

    private fun emitFrame(frame: RustVideoFrame) {
        _videoFrames.tryEmit(
            VideoFrame(
                width = frame.width,
                height = frame.height,
                timestampUs = frame.timestampUs,
                data = frame.data,
                stride = frame.stride,
            ),
        )
    }

    private fun emitMetrics(metrics: RustStreamMetrics) {
        _metrics.value = StreamMetrics(
            latencyMs = metrics.latencyMs,
            fps = metrics.fps,
            bitrateKbps = metrics.bitrateKbps,
            packetLoss = metrics.packetLoss,
            jitterMs = metrics.jitterMs,
        )
    }
}

fun RustEngineBridge.sendWebrtcTextInput(text: String) {
    webrtcSendInput(serializeInput(InputEvent.Text(text)))
}