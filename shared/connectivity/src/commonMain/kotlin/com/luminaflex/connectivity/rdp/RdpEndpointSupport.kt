package com.luminaflex.connectivity.rdp

import com.luminaflex.connectivity.util.formatHostPort
import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.TransportType

const val RDP_DEFAULT_PORT = 3389

fun isRdpHostId(hostId: String): Boolean {
    val trimmed = hostId.trim()
    return trimmed.startsWith("rdp://", ignoreCase = true) ||
        explicitRdpPort(trimmed) != null
}

fun isRdpHostAddress(address: String?): Boolean {
    if (address.isNullOrBlank()) return false
    return address.trim().startsWith("rdp://", ignoreCase = true)
}

fun isRdpTransport(profile: ConnectionProfile): Boolean = profile.preferredTransport == TransportType.RDP

fun isRdpSession(profile: ConnectionProfile, hostId: String): Boolean =
    isRdpTransport(profile) || isRdpHostId(hostId) || isRdpHostAddress(hostId)

fun explicitRdpPort(hostId: String): Int? {
    val withoutScheme = hostId.removePrefix("rdp://").removePrefix("RDP://")
    val hostPort = withoutScheme.substringAfter('@', withoutScheme)
    if (hostPort.count { it == ':' } > 1 && !hostPort.startsWith("[")) return null
    val portText = hostPort.substringAfterLast(':', "")
    val port = portText.toIntOrNull() ?: return null
    return port.takeIf { it == RDP_DEFAULT_PORT || it in 3389..3399 }
}

fun resolveRdpPort(profile: ConnectionProfile, hostId: String): Int {
    val fallback = profile.rdpPort.takeIf { it in 1..65535 } ?: RDP_DEFAULT_PORT
    val endpoint = hostId.trim().let { if (it.startsWith("rdp://", ignoreCase = true)) it.substring(6) else it }
    return parseHostPort(endpoint, fallback)?.port ?: fallback
}

fun formatRdpHostAddress(host: String, port: Int = RDP_DEFAULT_PORT): String = "rdp://${formatHostPort(host, port)}"
