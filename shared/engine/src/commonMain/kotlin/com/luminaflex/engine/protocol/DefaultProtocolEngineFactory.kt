package com.luminaflex.engine.protocol

import com.luminaflex.domain.connectivity.TransportRegistry
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.TransportType
import com.luminaflex.engine.rdp.RdpProtocolEngine
import com.luminaflex.engine.vnc.VncProtocolEngine
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.annotation.Singleton

@Singleton(binds = [ProtocolEngineFactory::class])
class DefaultProtocolEngineFactory(private val rustBridge: com.luminaflex.engine.rust.RustEngineBridge) : ProtocolEngineFactory {
    /**
     * Shared application-lifetime scope handed to VNC/RDP engines. Each engine launches a
     * cancellable child job (cancelled on disconnect) into this scope rather than owning its own
     * never-cancelled scope. One scope for the lifetime of this singleton factory avoids per-engine
     * scope leaks.
     */
    private val engineScope =
        CoroutineScope(
            SupervisorJob() + Dispatchers.Default +
                CoroutineExceptionHandler { _, throwable ->
                    println("lumina-engine: uncaught engine failure: $throwable")
                },
        )

    override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine =
        when (TransportRegistry.engineKind(transport)) {
            TransportRegistry.EngineKind.LUMINA_QUIC ->
                LuminaProtocolEngine(rustBridge, TransportType.QUIC)
            TransportRegistry.EngineKind.LUMINA_MOQ ->
                LuminaProtocolEngine(rustBridge, TransportType.MOQ)
            TransportRegistry.EngineKind.WEBRTC -> WebRtcProtocolEngine(rustBridge)
            TransportRegistry.EngineKind.VNC -> VncProtocolEngine(scope = engineScope)
            TransportRegistry.EngineKind.RDP -> RdpProtocolEngine(engineScope)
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
