package com.luminaflex.connectivity.vnc

import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.VncAuthMode

const val VNC_DEFAULT_PORT = 5900

private val VNC_PORT_RANGE = 5900..5999

fun isVncTransport(profile: ConnectionProfile): Boolean =
    profile.preferredTransport == TransportType.VNC

fun isVncHostAddress(address: String?): Boolean {
    val trimmed = address?.trim().orEmpty()
    if (trimmed.isEmpty()) return false
    if (trimmed.startsWith("vnc://", ignoreCase = true)) return true
    val endpoint = trimmed.substringAfterLast('@')
    val port = parseHostPort(endpoint, VNC_DEFAULT_PORT)?.port ?: return false
    return port in VNC_PORT_RANGE
}

fun isVncSession(profile: ConnectionProfile, hostAddress: String?): Boolean =
    isVncTransport(profile) || isVncHostAddress(hostAddress) || isVncHostId(profile.hostId)

fun isVncHostId(hostId: String): Boolean {
    val trimmed = hostId.trim()
    if (trimmed.startsWith("vnc://", ignoreCase = true)) return true
    if (trimmed.startsWith("vnc:", ignoreCase = true)) return true
    val port = parseHostPort(trimmed, VNC_DEFAULT_PORT)?.port ?: return false
    return port in VNC_PORT_RANGE
}

fun formatVncHostAddress(host: String, port: Int = VNC_DEFAULT_PORT): String =
    if (host.startsWith("vnc://", ignoreCase = true)) {
        host
    } else {
        "vnc://$host:$port"
    }

fun resolveVncPort(profile: ConnectionProfile, hostAddress: String?): Int {
    if (profile.vncPort in VNC_PORT_RANGE) return profile.vncPort
    val fromAddress = hostAddress?.let { parseHostPort(it, VNC_DEFAULT_PORT)?.port }
    if (fromAddress != null && fromAddress in VNC_PORT_RANGE) return fromAddress
    return VNC_DEFAULT_PORT
}

fun defaultVncAuthMode(profile: ConnectionProfile): VncAuthMode =
    profile.vncAuthMode