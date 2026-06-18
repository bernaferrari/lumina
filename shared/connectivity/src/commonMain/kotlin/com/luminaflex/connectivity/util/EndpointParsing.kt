package com.luminaflex.connectivity.util

internal data class HostPort(
    val host: String,
    val port: Int,
)

internal fun formatHostPort(host: String, port: Int): String = "$host:$port"

internal fun parseHostPort(value: String, defaultPort: Int): HostPort? {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return null

    val atIndex = trimmed.lastIndexOf('@')
    val endpoint = if (atIndex >= 0) trimmed.substring(atIndex + 1) else trimmed

    val colonIndex = endpoint.lastIndexOf(':')
    if (colonIndex <= 0 || colonIndex == endpoint.length - 1) {
        return HostPort(host = endpoint, port = defaultPort)
    }

    val host = endpoint.substring(0, colonIndex)
    val port = endpoint.substring(colonIndex + 1).toIntOrNull() ?: return null
    return HostPort(host = host, port = port)
}

internal data class PreconnectEntry(
    val id: String,
    val displayName: String,
    val host: String,
    val port: Int,
)

internal fun parsePreconnectEntry(raw: String, defaultPort: Int): PreconnectEntry? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    if (trimmed.startsWith("vnc://", ignoreCase = true)) {
        val hostPort = parseHostPort(trimmed.removePrefix("vnc://").removePrefix("VNC://"), 5900)
            ?: return null
        return PreconnectEntry(
            id = "vnc_${hostPort.host}",
            displayName = hostPort.host,
            host = hostPort.host,
            port = hostPort.port,
        )
    }

    val at = trimmed.indexOf('@')
    if (at > 0) {
        val name = trimmed.substring(0, at)
        val hostPort = parseHostPort(trimmed.substring(at + 1), defaultPort) ?: return null
        return PreconnectEntry(name, name, hostPort.host, hostPort.port)
    }

    val parts = trimmed.split(':')
    if (parts.size >= 3) {
        val port = parts.last().toIntOrNull() ?: return null
        val host = parts[parts.size - 2]
        val name = parts.dropLast(2).joinToString(":")
        val label = name.ifBlank { host }
        return PreconnectEntry(label, label, host, port)
    }

    val hostPort = parseHostPort(trimmed, defaultPort) ?: return null
    return PreconnectEntry(
        id = "preconnect_${hostPort.host}",
        displayName = hostPort.host,
        host = hostPort.host,
        port = hostPort.port,
    )
}