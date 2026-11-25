package com.lumina.engine.protocol

import com.lumina.domain.connectivity.TransportRegistry
import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.model.Capability
import com.lumina.domain.model.TransportType
import com.lumina.engine.rdp.RdpProtocolEngine
import com.lumina.engine.vnc.VncProtocolEngine
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.annotation.Singleton

@Singleton(binds = [ProtocolEngineFactory::class])
class DefaultProtocolEngineFactory(private val rustBridge: com.lumina.engine.rust.RustEngineBridge) : ProtocolEngineFactory {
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
                    LuminaLog.error("DefaultProtocolEngineFactory", "Uncaught engine failure", throwable)
                },
        )

    override fun create(transport: TransportType, capabilities: Capability): ProtocolEngine =
        when (TransportRegistry.engineKind(transport)) {
            TransportRegistry.EngineKind.LUMINA_QUIC ->
                LuminaProtocolEngine(rustBridge.newViewerBridge(), TransportType.QUIC)
            TransportRegistry.EngineKind.LUMINA_MOQ ->
                LuminaProtocolEngine(rustBridge.newViewerBridge(), TransportType.MOQ)
            TransportRegistry.EngineKind.WEBRTC -> WebRtcProtocolEngine(rustBridge.newViewerBridge())
            TransportRegistry.EngineKind.VNC -> VncProtocolEngine(scope = engineScope)
            TransportRegistry.EngineKind.RDP -> RdpProtocolEngine(engineScope)
            TransportRegistry.EngineKind.GLIFF -> com.lumina.engine.gliff.GliffProtocolEngine(engineScope)
        }

    override fun supportedTransports(): List<TransportType> = listOf(
        TransportType.QUIC,
        TransportType.RELAY,
        TransportType.VNC,
        TransportType.WEBRTC,
        TransportType.RDP,
        TransportType.GLIFF,
        TransportType.MOQ,
    )
}
