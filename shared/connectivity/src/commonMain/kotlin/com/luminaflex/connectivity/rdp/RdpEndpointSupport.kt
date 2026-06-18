package com.luminaflex.connectivity.rdp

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

fun isRdpTransport(profile: ConnectionProfile): Boolean =
    profile.preferredTransport == TransportType.RDP

fun isRdpSession(profile: ConnectionProfile, hostId: String): Boolean =
    isRdpTransport(profile) || isRdpHostId(hostId) || isRdpHostAddress(hostId)

fun explicitRdpPort(hostId: String): Int? {
    val withoutScheme = hostId.removePrefix("rdp://").removePrefix("RDP://")
    val hostPort = withoutScheme.substringAfter('@', withoutScheme)
    val portText = hostPort.substringAfterLast(':', "")
    val port = portText.toIntOrNull() ?: return null
    return port.takeIf { it == RDP_DEFAULT_PORT || it in 3389..3399 }
}

fun resolveRdpPort(profile: ConnectionProfile, hostId: String): Int =
    explicitRdpPort(hostId) ?: profile.rdpPort

fun formatRdpHostAddress(host: String, port: Int = RDP_DEFAULT_PORT): String =
    "rdp://${host.trim()}:$port"