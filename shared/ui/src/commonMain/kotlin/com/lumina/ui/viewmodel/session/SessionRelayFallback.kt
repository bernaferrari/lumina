package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.relay.isRelayDeviceId
import com.lumina.domain.connectivity.SessionTransportPolicy
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.relayRoutingPasswordFor

/** One route change after a real direct connection failure, never after a trust rejection. */
internal fun relayFallbackProfile(
    profile: ConnectionProfile,
    config: LuminaConfig,
    negotiated: NegotiatedSession,
    failure: Throwable,
    videoEnabled: Boolean,
): ConnectionProfile? {
    if (!videoEnabled ||
        !profile.directP2P ||
        !config.connectivity.relayFallback ||
        negotiated.agreed.transport != TransportType.QUIC ||
        negotiated.hostAddress.isNullOrBlank() ||
        negotiated.hostCertB64.isNullOrBlank() ||
        negotiated.e2eeCredential.isNullOrBlank()
    ) {
        return null
    }
    if (profile.tailscaleEnabled || (config.connectivity.tailscaleEnabled && config.connectivity.preferTailscaleOverLan)) return null
    val relayUrl = profile.relayUrl ?: config.connectivity.relayUrl
    val routingId = profile.relayDeviceId
    val routingPassword = profile.relayRoutingPassword?.takeIf { profile.relayUrl != null } ?: if (relayUrl != null && routingId != null) {
        config.relayRoutingPasswordFor(routingId, relayUrl)
    } else {
        null
    }
    if (routingPassword.isNullOrBlank() ||
        profile.relayDeviceId?.let(::isRelayDeviceId) != true ||
        relayUrl.isNullOrBlank() ||
        config.security.pairingCertificates[profile.hostId] != negotiated.hostCertB64 ||
        SessionTransportPolicy.relayTransportType(config, profile) != TransportType.WEBRTC ||
        SessionLifecyclePolicy.reconnectReason(failure, "") == null
    ) {
        return null
    }
    // The same saved identity and routing credentials flow through the normal
    // paired relay negotiation. Disabling direct routes also prevents a loop.
    return profile.copy(directP2P = false)
}
