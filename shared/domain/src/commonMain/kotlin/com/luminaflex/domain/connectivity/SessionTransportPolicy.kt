package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.forRelaySession
import com.luminaflex.domain.model.toTransportType

/**
 * Single place for LAN vs relay transport coercion (replaces scattered WEBRTC overrides).
 */
object SessionTransportPolicy {
    fun effectivePreference(config: LuminaConfig, profile: ConnectionProfile): TransportPreference {
        return profile.preferredTransportOverride ?: config.app.transportPreference
    }

    fun clientTransportType(config: LuminaConfig, profile: ConnectionProfile): TransportType =
        effectivePreference(config, profile).toTransportType()

    fun relayTransportType(config: LuminaConfig, profile: ConnectionProfile): TransportType =
        effectivePreference(config, profile).forRelaySession()

    /** Relay `connect` JSON `transport` field. */
    fun relayTransportWireName(config: LuminaConfig, profile: ConnectionProfile): String =
        when (relayTransportType(config, profile)) {
            TransportType.MOQ -> "MOQ"
            TransportType.QUIC -> "QUIC"
            TransportType.WEBRTC, TransportType.WEBTRANSPORT, TransportType.RELAY -> "WEBRTC"
            else -> "WEBRTC"
        }

    fun applyRelayCaps(
        hostCaps: com.luminaflex.domain.model.Capability,
        clientCaps: com.luminaflex.domain.model.Capability,
        transport: TransportType,
    ): Pair<com.luminaflex.domain.model.Capability, com.luminaflex.domain.model.Capability> =
        hostCaps.copy(transport = transport) to clientCaps.copy(transport = transport)
}