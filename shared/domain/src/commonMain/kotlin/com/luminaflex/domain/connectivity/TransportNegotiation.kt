package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.toTransportType

/**
 * Single Kotlin negotiator for Lumina-native transport (QUIC / WebRTC / MOQ / RELAY).
 * VNC/RDP are forced in [com.luminaflex.connectivity.usecase.ConnectToHostUseCase] after negotiate.
 */
object TransportNegotiation {
    fun pickTransport(
        host: TransportType,
        client: TransportType,
        preference: TransportPreference,
    ): TransportType {
        if (host == client) return host
        if (preference != TransportPreference.AUTO) {
            val want = preference.toTransportType()
            if (host == want || client == want) return want
        }
        val preferred = when (preference) {
            TransportPreference.AUTO -> TransportType.QUIC
            else -> preference.toTransportType()
        }
        return pickIntersecting(host, client, preferred)
    }

    /** Aligns with Rust `pick_transport` priority when host ≠ client. */
    private fun pickIntersecting(
        host: TransportType,
        client: TransportType,
        preferred: TransportType,
    ): TransportType {
        if (host == client) return host
        val candidates = linkedSetOf(host, client, preferred)
        val priority = listOf(
            TransportType.MOQ,
            TransportType.QUIC,
            TransportType.RELAY,
            TransportType.WEBRTC,
            TransportType.WEBTRANSPORT,
        )
        for (p in priority) {
            if (p in candidates) return p
        }
        return host
    }
}