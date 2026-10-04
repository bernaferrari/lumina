package com.lumina.connectivity.util

import com.lumina.connectivity.tailscale.isTailscaleAddress
import com.lumina.domain.model.ConnectivityPath

/** Classifies a native SocketAddr after authentication, never an advertised or requested address. */
fun authenticatedEndpointPath(endpoint: String, requested: ConnectivityPath?): ConnectivityPath? {
    if (endpoint.contains('@') || endpoint.contains("://")) return null
    val host = parseHostPort(endpoint, 4433)?.host ?: return null
    val ipv4 = host.split('.').takeIf { it.size == 4 }?.mapNotNull { it.toIntOrNull() }
        ?.takeIf { it.size == 4 && it.all { octet -> octet in 0..255 } }
    val ipv6 = isIpv6Literal(host)
    if (ipv4 == null && !ipv6) return null
    // The peer's private IP cannot establish whether a configured tunnel was used.
    if (requested == ConnectivityPath.WIREGUARD || requested == ConnectivityPath.RELAY) return requested
    if (isTailscaleAddress(host)) return ConnectivityPath.TAILSCALE
    val privateIpv4 = ipv4?.let {
        when (it[0]) {
            10 -> true
            172 -> it[1] in 16..31
            192 -> it[1] == 168
            169 -> it[1] == 254
            else -> false
        }
    } == true
    val prefix = host.substringBefore(':').toIntOrNull(16) ?: 0
    val localIpv6 = ipv6 && ((prefix and 0xfe00) == 0xfc00 || (prefix and 0xffc0) == 0xfe80)
    return if (privateIpv4 || localIpv6) ConnectivityPath.DIRECT_P2P else ConnectivityPath.MANUAL
}
