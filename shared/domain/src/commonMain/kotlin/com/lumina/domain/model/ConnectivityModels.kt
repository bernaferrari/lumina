package com.lumina.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class ConnectivityPath {
    MANUAL,
    MDNS,
    DIRECT_P2P,
    TAILSCALE,
    WIREGUARD,
    RELAY,
    PRECONNECT,
}

@Serializable
data class ResolvedEndpoint(
    val hostAddress: String?,
    val relayEndpoint: String? = null,
    val relaySessionId: String? = null,
    val relayToken: String? = null,
    val hostCertB64: String? = null,
    /** Missing allows local configuration. An explicit empty list requires host-only ICE. */
    val iceServers: List<IceServerConfig>? = null,
    val path: ConnectivityPath = ConnectivityPath.MANUAL,
    val latencyMs: Double? = null,
    val encrypted: Boolean = true,
    /** Ephemeral relay authorization; never saved as a device password. */
    val sessionCredential: String? = null,
    val relayTransport: TransportType? = null,
    /** Untrusted routing hints; native QUIC verifies the same pinned certificate on every route. */
    val hostAddressCandidates: List<String> = emptyList(),
)
