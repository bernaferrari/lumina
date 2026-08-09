package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.toTransportType

/**
 * Single Kotlin negotiator for Lumina-native transport (QUIC / WebRTC / MOQ / RELAY).
 * VNC/RDP are forced in [com.luminaflex.connectivity.usecase.ConnectToHostUseCase] after negotiate.
 */
object TransportNegotiation {
    /**
     * Higher-priority transports win among mutually-supported options.
     * Mirrors the Rust `pick_transport` preference order.
     */
    private val priority =
        listOf(
            TransportType.MOQ,
            TransportType.QUIC,
            TransportType.RELAY,
            TransportType.WEBRTC,
            TransportType.WEBTRANSPORT,
        )

    /**
     * Picks a transport that BOTH sides can actually speak.
     *
     * Each peer advertises a single transport via [com.luminaflex.domain.model.Capability],
     * so this models that value as a singleton set and delegates to the set-based overload.
     *
     * @return a transport in the host/client intersection, or `null` when the peers share no
     *   mutually-supported transport (the caller MUST treat this as a hard failure — never
     *   invent a third option).
     */
    fun pickTransport(host: TransportType, client: TransportType, preference: TransportPreference): TransportType? =
        pickTransport(setOf(host), setOf(client), preference)

    /**
     * True intersection negotiation: the result is ALWAYS in `hostSupported ∩ clientSupported`.
     * `preference` only breaks ties AMONG mutually-supported options — it can never inject a
     * transport that only one side (or neither) supports. If the intersection is empty there is
     * no common transport and this returns `null`.
     */
    fun pickTransport(
        hostSupported: Set<TransportType>,
        clientSupported: Set<TransportType>,
        preference: TransportPreference,
    ): TransportType? {
        val intersection = hostSupported.intersect(clientSupported)
        if (intersection.isEmpty()) return null
        // An explicit (non-AUTO) preference wins, but only if both peers actually support it.
        if (preference != TransportPreference.AUTO) {
            val wanted = preference.toTransportType()
            if (wanted in intersection) return wanted
        }
        // Otherwise pick the highest-priority mutually-supported transport.
        return priority.firstOrNull { it in intersection } ?: intersection.first()
    }
}
