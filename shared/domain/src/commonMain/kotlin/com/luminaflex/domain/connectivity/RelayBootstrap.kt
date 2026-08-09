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
    /** Full TURN URL list (udp/tcp/tls). Preferred over single [turnUrl]. */
    val turnUrls: List<String> = emptyList(),
    val turnUsername: String? = null,
    val turnCredential: String? = null,
    /** Unix epoch seconds when [turnCredential] expires (TURN REST mode). */
    val turnCredentialExpiry: Long? = null,
    /** `"rest"` for time-limited HMAC credentials, `"static"` for legacy. */
    val turnCredentialMode: String? = null,
    val iceServers: List<IceServerConfig> = emptyList(),
    val turnConfigured: Boolean? = null,
)

fun RelayBootstrapResponse.applyTo(connectivity: ConnectivitySettings): ConnectivitySettings {
    val stun = stunUrls.filter { it.isNotBlank() }.ifEmpty { connectivity.stunUrls }
    val turnList = turnUrls.map { it.trim() }.filter { it.isNotEmpty() }
    val primaryTurn =
        turnUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: turnList.firstOrNull()
            ?: connectivity.turnUrl
    val bootstrapIce =
        iceServers
            .map { server ->
                server.copy(urls = server.urls.map { it.trim() }.filter { it.isNotEmpty() })
            }.filter { it.urls.isNotEmpty() }
    return connectivity.copy(
        relayUrl = relayUrl?.trim()?.takeIf { it.isNotEmpty() } ?: connectivity.relayUrl,
        stunUrls = stun,
        turnUrl = primaryTurn,
        turnUsername = turnUsername?.trim()?.takeIf { it.isNotEmpty() } ?: connectivity.turnUsername,
        turnCredential = turnCredential?.trim()?.takeIf { it.isNotEmpty() } ?: connectivity.turnCredential,
        // Prefer the full ICE list from the relay so UDP+TCP+TURNS survive restart.
        iceServers = bootstrapIce.ifEmpty { connectivity.iceServers },
    )
}
