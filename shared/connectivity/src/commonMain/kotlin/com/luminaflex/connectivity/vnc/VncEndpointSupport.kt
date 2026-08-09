package com.luminaflex.connectivity.vnc

import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.VncAuthMode

const val VNC_DEFAULT_PORT = 5900

private val VNC_PORT_RANGE = 5900..5999

fun isVncTransport(profile: ConnectionProfile): Boolean = profile.preferredTransport == TransportType.VNC

fun isVncHostAddress(address: String?): Boolean {
    val trimmed = address?.trim().orEmpty()
    if (trimmed.isEmpty()) return false
    if (trimmed.startsWith("vnc://", ignoreCase = true)) return true
    val endpoint = trimmed.substringAfterLast('@')
    return explicitVncPort(endpoint) != null
}

fun isVncSession(profile: ConnectionProfile, hostAddress: String?): Boolean =
    isVncTransport(profile) || isVncHostAddress(hostAddress) || isVncHostId(profile.hostId)

/** True when the saved profile targets macOS screen sharing (ARD / SSH curtain / touch bar). */
fun isMacOsVncTarget(profile: ConnectionProfile): Boolean = profile.vncAuthMode == com.luminaflex.domain.model.VncAuthMode.MACOS_LOGIN ||
    profile.vncAuthMode == com.luminaflex.domain.model.VncAuthMode.AUTO ||
    profile.sshTunnel != null

fun isVncHostId(hostId: String): Boolean {
    val trimmed = hostId.trim()
    if (trimmed.startsWith("vnc://", ignoreCase = true)) return true
    if (trimmed.startsWith("vnc:", ignoreCase = true)) return true
    return explicitVncPort(trimmed) != null
}

/** Returns the port only when the endpoint explicitly specifies a VNC port (5900–5999). */
private fun explicitVncPort(endpoint: String): Int? {
    val colonIndex = endpoint.lastIndexOf(':')
    if (colonIndex <= 0 || colonIndex == endpoint.length - 1) return null
    val port = endpoint.substring(colonIndex + 1).toIntOrNull() ?: return null
    return port.takeIf { it in VNC_PORT_RANGE }
}

fun formatVncHostAddress(host: String, port: Int = VNC_DEFAULT_PORT): String = if (host.startsWith("vnc://", ignoreCase = true)) {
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

fun defaultVncAuthMode(profile: ConnectionProfile): VncAuthMode = profile.vncAuthMode

/** Normalizes `vnc://host:5900` deep links into a session host id. */
fun parseVncDeepLinkHost(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return trimmed
    if (isVncHostId(trimmed)) return trimmed
    val withoutScheme =
        trimmed
            .removePrefix("vnc://")
            .removePrefix("VNC://")
            .removePrefix("vnc:")
            .removePrefix("VNC:")
    val parsed = parseHostPort(withoutScheme, VNC_DEFAULT_PORT)
    return if (parsed != null) {
        formatVncHostAddress(parsed.host, parsed.port)
    } else {
        val profile =
            ConnectionProfile(
                id = "deeplink",
                name = trimmed,
                hostId = trimmed,
                preferredTransport = TransportType.VNC,
            )
        formatVncHostAddress(
            withoutScheme.substringBeforeLast(':'),
            resolveVncPort(profile, trimmed),
        )
    }
}
