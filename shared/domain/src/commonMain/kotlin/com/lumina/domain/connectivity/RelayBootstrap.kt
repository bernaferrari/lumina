package com.lumina.domain.connectivity

import com.lumina.domain.model.ConnectivitySettings
import com.lumina.domain.model.IceServerConfig
import kotlinx.serialization.Serializable

/** Response from `GET /v1/bootstrap` on a Lumina relay. */
@Serializable
data class RelayBootstrapResponse(
    val relayUrl: String? = null,
    val stunUrls: List<String>? = null,
    val turnUrl: String? = null,
    /** Full TURN URL list (udp/tcp/tls). Preferred over single [turnUrl]. */
    val turnUrls: List<String> = emptyList(),
    val turnUsername: String? = null,
    val turnCredential: String? = null,
    /** Unix epoch seconds when [turnCredential] expires (TURN REST mode). */
    val turnCredentialExpiry: Long? = null,
    /** `"rest"` for time-limited HMAC credentials, `"static"` for legacy. */
    val turnCredentialMode: String? = null,
    /** Missing allows local configuration. An explicit empty list requires host-only ICE. */
    val iceServers: List<IceServerConfig>? = null,
    val turnConfigured: Boolean? = null,
)

fun RelayBootstrapResponse.applyTo(connectivity: ConnectivitySettings): ConnectivitySettings {
    // A fresh ICE advertisement replaces all previously saved servers, including
    // legacy fields that would otherwise bring back a removed STUN or TURN URL.
    val advertised = iceServers != null || stunUrls != null || turnUrls.isNotEmpty() || turnUrl != null
    val next = connectivity.copy(relayUrl = relayUrl?.trim()?.takeIf { it.isNotEmpty() } ?: connectivity.relayUrl)
    if (!advertised) return next
    val servers = iceServers.orEmpty()
        .map { server -> server.copy(urls = server.urls.map { it.trim() }.filter { it.isNotEmpty() }) }
        .filter { it.urls.isNotEmpty() }
    val hostOnly = iceServers != null && servers.isEmpty()
    val primaryTurn = turnUrl?.trim()?.takeIf { it.isNotEmpty() }
        ?: turnUrls.firstOrNull { it.isNotBlank() }?.trim()
    return next.copy(
        stunUrls = if (hostOnly) emptyList() else stunUrls.orEmpty().filter { it.isNotBlank() },
        turnUrl = primaryTurn.takeUnless { hostOnly },
        turnUsername = turnUsername?.trim()?.takeIf { !hostOnly && it.isNotEmpty() },
        turnCredential = turnCredential?.trim()?.takeIf { !hostOnly && it.isNotEmpty() },
        iceServers = servers,
    )
}
