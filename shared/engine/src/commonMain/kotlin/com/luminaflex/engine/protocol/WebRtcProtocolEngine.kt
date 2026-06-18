package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.platform.resolveHostCertPath
import com.luminaflex.engine.platform.stageRelayHostCert
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.engine.rust.sendTextInput
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** WebRTC data-channel fallback — Rust [lumina-transport::webrtc] + relay signaling. */
class WebRtcProtocolEngine(
    private val bridge: RustEngineBridge,
) : ProtocolEngine {

    override val transport: TransportType = TransportType.WEBRTC
    override var isConnected: Boolean = false
        private set

    private val streams = RustStreamChannels()
    private val _displays = kotlinx.coroutines.flow.MutableStateFlow(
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

    override fun observeVideoFrames(): Flow<VideoFrame> = streams.videoFrames.asSharedFlow()
    override fun observeMetrics(): Flow<com.luminaflex.domain.model.StreamMetrics> =
        streams.metrics.asStateFlow()
    override fun observeDisplays(): Flow<List<RemoteDisplay>> = _displays.asStateFlow()
    override fun observeClipboard(): Flow<String> = streams.clipboard.asSharedFlow()

    override suspend fun connect(session: NegotiatedSession): Result<Unit> = runCatching {
        val signalingUrl = session.relayEndpoint
            ?: error("WebRTC requires a relay signaling endpoint")
        val certPath = session.hostCertB64?.let(::stageRelayHostCert)?.let(::resolveHostCertPath)
            ?: session.certPath?.let(::resolveHostCertPath)
            ?: resolveHostCertPath("host-cert.der")
        bridge.webrtcConnect(
            signalingUrl = signalingUrl,
            sessionId = session.sessionId,
            sessionToken = session.relayToken,
            certPath = certPath,
            stunUrl = session.iceServers.takeIf { it.isNotEmpty() }?.let { servers ->
                Json.encodeToString(servers)
            },
        )
        isConnected = true

        bridge.startWebrtcFramePump(
            frameCallback = streams::emitFrame,
            metricsCallback = streams::emitMetrics,
        )
        bridge.startWebrtcControlPump { text -> streams.clipboard.tryEmit(text) }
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
}

fun RustEngineBridge.sendWebrtcTextInput(text: String) {
    webrtcSendInput(serializeInput(InputEvent.Text(text)))
}