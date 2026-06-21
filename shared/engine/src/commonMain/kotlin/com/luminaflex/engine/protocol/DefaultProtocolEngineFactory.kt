package com.luminaflex.engine.protocol

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.connectivity.TransportRegistry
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
        when (TransportRegistry.engineKind(transport)) {
            TransportRegistry.EngineKind.LUMINA_QUIC ->
                LuminaProtocolEngine(rustBridge, TransportType.QUIC)
            TransportRegistry.EngineKind.LUMINA_MOQ ->
                LuminaProtocolEngine(rustBridge, TransportType.MOQ)
            TransportRegistry.EngineKind.WEBRTC -> WebRtcProtocolEngine(rustBridge)
            TransportRegistry.EngineKind.VNC -> VncProtocolEngine()
            TransportRegistry.EngineKind.RDP -> RdpProtocolEngine()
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