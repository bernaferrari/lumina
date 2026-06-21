package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.rdp.RdpProtocolEngine
import com.luminaflex.engine.vnc.VncProtocolEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.koin.core.annotation.Singleton

@Singleton(binds = [ProtocolEngineFactory::class])
class DefaultProtocolEngineFactory(
    private val rustBridge: com.luminaflex.engine.rust.RustEngineBridge,
) : ProtocolEngineFactory {

    override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine =
        when (transport) {
            TransportType.QUIC, TransportType.RELAY ->
                LuminaProtocolEngine(rustBridge, TransportType.QUIC)
            TransportType.MOQ ->
                LuminaProtocolEngine(rustBridge, TransportType.MOQ)
            TransportType.VNC -> VncProtocolEngine()
            TransportType.WEBRTC, TransportType.WEBTRANSPORT -> WebRtcProtocolEngine(rustBridge)
            TransportType.RDP -> RdpProtocolEngine()
        }

    override fun supportedTransports(): List<TransportType> = listOf(
        TransportType.QUIC,
        TransportType.RELAY,
        TransportType.VNC,
        TransportType.WEBRTC,
        TransportType.RDP,
        TransportType.MOQ,
    )
}