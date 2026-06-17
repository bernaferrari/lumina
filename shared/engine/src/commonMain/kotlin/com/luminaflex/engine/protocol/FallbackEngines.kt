package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.vnc.VncProtocolEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.koin.core.annotation.Singleton

/** WebRTC data-channel fallback for NAT-heavy environments. */
class WebRtcProtocolEngine : ProtocolEngine {
    override val transport = TransportType.WEBRTC
    override val isConnected = false

    override suspend fun connect(session: NegotiatedSession) =
        Result.failure<Unit>(UnsupportedOperationException("WebRTC engine pending implementation"))

    override suspend fun disconnect() = Result.success(Unit)
    override fun observeVideoFrames(): Flow<VideoFrame> = emptyFlow()
    override fun observeMetrics(): Flow<StreamMetrics> = emptyFlow()
    override suspend fun sendInputEvent(event: InputEvent) = Result.success(Unit)
    override suspend fun sendClipboard(data: ClipboardPayload) = Result.success(Unit)
    override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
        Result.failure(UnsupportedOperationException("WebRTC file transfer pending"))
    override suspend fun startAudio() = Result.success(Unit)
    override suspend fun stopAudio() = Result.success(Unit)
    override suspend fun sendAudioFrame(frame: AudioFrame) = Result.success(Unit)
}

@Singleton(binds = [ProtocolEngineFactory::class])
class DefaultProtocolEngineFactory(
    private val rustBridge: com.luminaflex.engine.rust.RustEngineBridge,
) : ProtocolEngineFactory {

    override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine =
        when (transport) {
            TransportType.QUIC, TransportType.RELAY -> LuminaProtocolEngine(rustBridge)
            TransportType.VNC -> VncProtocolEngine()
            TransportType.WEBRTC, TransportType.WEBTRANSPORT -> WebRtcProtocolEngine()
            TransportType.RDP -> error("RDP transport is not implemented")
        }

    override fun supportedTransports(): List<TransportType> = listOf(
        TransportType.QUIC,
        TransportType.RELAY,
        TransportType.VNC,
    )
}