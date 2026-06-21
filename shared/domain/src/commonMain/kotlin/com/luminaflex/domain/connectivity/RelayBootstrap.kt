package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.ConnectivitySettings
import com.luminaflex.domain.model.IceServerConfig
import kotlinx.serialization.Serializable

/** Response from `GET /v1/bootstrap` on a Lumina relay. */
@Serializable
data class RelayBootstrapResponse(
    val relayUrl: String? = null,
    val stunUrls: List<String> = emptyList(),
    val turnUrl: String? = null,
    val turnUsername: String? = null,
    val turnCredential: String? = null,
    val iceServers: List<IceServerConfig> = emptyList(),
)

fun RelayBootstrapResponse.applyTo(connectivity: ConnectivitySettings): ConnectivitySettings {
    val stun = stunUrls.filter { it.isNotBlank() }.ifEmpty { connectivity.stunUrls }
    return connectivity.copy(
        relayUrl = relayUrl?.trim()?.takeIf { it.isNotEmpty() } ?: connectivity.relayUrl,
        stunUrls = stun,
        turnUrl = turnUrl?.trim()?.takeIf { it.isNotEmpty() } ?: connectivity.turnUrl,
        turnUsername = turnUsername?.trim()?.takeIf { it.isNotEmpty() } ?: connectivity.turnUsername,
        turnCredential = turnCredential?.trim()?.takeIf { it.isNotEmpty() } ?: connectivity.turnCredential,
    )
}