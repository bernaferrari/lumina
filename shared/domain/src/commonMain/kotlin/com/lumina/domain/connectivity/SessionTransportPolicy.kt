package com.lumina.domain.connectivity

import com.lumina.domain.connectivity.TransportRegistry.relayWireName
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.availableIn
import com.lumina.domain.model.forRelaySession
import com.lumina.domain.model.toTransportType

/**
 * Single place for LAN vs relay transport coercion (replaces scattered WEBRTC overrides).
 */
object SessionTransportPolicy {
    fun effectivePreference(config: LuminaConfig, profile: ConnectionProfile): TransportPreference =
        (profile.preferredTransportOverride ?: config.app.transportPreference)
            .availableIn(config.features.developerMode)

    fun clientTransportType(config: LuminaConfig, profile: ConnectionProfile): TransportType =
        effectivePreference(config, profile).toTransportType()

    fun relayTransportType(config: LuminaConfig, profile: ConnectionProfile): TransportType =
        effectivePreference(config, profile).forRelaySession()

    /** Relay `connect` JSON `transport` field. */
    fun relayTransportWireName(config: LuminaConfig, profile: ConnectionProfile): String =
        relayWireName(relayTransportType(config, profile))

    fun applyRelayCaps(
        hostCaps: com.lumina.domain.model.Capability,
        clientCaps: com.lumina.domain.model.Capability,
        transport: TransportType,
    ): Pair<com.lumina.domain.model.Capability, com.lumina.domain.model.Capability> =
        hostCaps.copy(transport = transport) to clientCaps.copy(transport = transport)
}
