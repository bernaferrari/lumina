package com.lumina.domain.connectivity

import com.lumina.domain.model.TransportType

/** Central map for relay wire names and engine routing (extend here for new transports). */
object TransportRegistry {
    enum class EngineKind {
        LUMINA_QUIC,
        LUMINA_MOQ,
        WEBRTC,
        VNC,
        RDP,
        GLIFF,
    }

    fun relayWireName(transport: TransportType): String = when (transport) {
        TransportType.MOQ -> "MOQ"
        TransportType.QUIC -> "QUIC"
        TransportType.WEBRTC, TransportType.WEBTRANSPORT, TransportType.RELAY -> "WEBRTC"
        else -> "WEBRTC"
    }

    fun engineKind(transport: TransportType): EngineKind = when (transport) {
        TransportType.QUIC, TransportType.RELAY -> EngineKind.LUMINA_QUIC
        TransportType.MOQ -> EngineKind.LUMINA_MOQ
        TransportType.WEBRTC, TransportType.WEBTRANSPORT -> EngineKind.WEBRTC
        TransportType.VNC -> EngineKind.VNC
        TransportType.RDP -> EngineKind.RDP
        TransportType.GLIFF -> EngineKind.GLIFF
    }

    fun luminaNativeTransports(): Set<TransportType> = setOf(
        TransportType.QUIC,
        TransportType.MOQ,
        TransportType.WEBRTC,
        TransportType.WEBTRANSPORT,
        TransportType.RELAY,
    )
}
