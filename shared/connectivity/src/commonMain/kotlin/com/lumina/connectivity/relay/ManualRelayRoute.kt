package com.lumina.connectivity.relay

import com.lumina.connectivity.util.formatHostPort
import io.ktor.http.Url
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** Canonical origin that owns the relay's device IDs and credentials. */
fun relayCredentialOrigin(value: String?): String? {
    if (value.isNullOrBlank() || "://" !in value) return null
    val url = runCatching { Url(value.trim()) }.getOrNull() ?: return null
    val scheme = url.protocol.name
    if (scheme !in setOf("http", "https") ||
        url.host.isBlank() ||
        !url.user.isNullOrEmpty() ||
        !url.password.isNullOrEmpty()
    ) {
        return null
    }
    val host = url.host.removePrefix("[").removeSuffix("]").lowercase()
    val authority = if (url.port == url.protocol.defaultPort) {
        if (':' in host) "[$host]" else host
    } else {
        formatHostPort(host, url.port)
    }
    return "$scheme://$authority"
}

@OptIn(ExperimentalEncodingApi::class)
fun manualRelayHostId(relayUrl: String, deviceId: String): String? {
    val origin = relayCredentialOrigin(relayUrl) ?: return null
    if (!isRelayDeviceId(deviceId)) return null
    val encodedOrigin = Base64.UrlSafe.encode(origin.encodeToByteArray()).trimEnd('=')
    return "relay_${encodedOrigin}_$deviceId"
}
