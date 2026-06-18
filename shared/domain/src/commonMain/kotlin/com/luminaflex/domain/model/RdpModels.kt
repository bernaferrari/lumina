package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

/** Saved RDP machine (Screens-style Windows connection). */
@Serializable
data class RdpMachine(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 3389,
    val username: String,
    val domain: String? = null,
) {
    fun toConnectionProfile(): ConnectionProfile = ConnectionProfile(
        id = id,
        name = name,
        hostId = hostEndpointId(),
        preferredTransport = TransportType.RDP,
        rdpPort = port,
        rdpUsername = username,
        rdpDomain = domain,
    )

    fun hostEndpointId(): String = "rdp://$host:$port"
}