package com.luminaflex.connectivity.util

/** A normalized computer address suitable for a saved protocol connection. */
data class ProtocolComputerAddress(val host: String, val port: Int)

/** Accept a bare host or matching protocol URL, optionally with an explicit port. */
fun parseProtocolComputerAddress(value: String, protocol: String, defaultPort: Int): ProtocolComputerAddress? {
    val trimmed = value.trim()
    val endpoint = if (trimmed.startsWith("$protocol://", ignoreCase = true)) trimmed.substring(protocol.length + 3) else trimmed
    // Credentials belong in their dedicated fields; do not silently discard URL userinfo.
    if (endpoint.contains('@') || endpoint.contains("://")) return null
    val parsed = parseHostPort(endpoint, defaultPort) ?: return null
    return ProtocolComputerAddress(parsed.host, parsed.port)
}

internal data class HostPort(val host: String, val port: Int)

internal fun formatHostPort(host: String, port: Int): String {
    val normalized = host.trim()
    val bracketed = normalized.startsWith("[") && normalized.endsWith("]")
    val raw = normalized.removePrefix("[").removeSuffix("]")
    return if (raw.contains(':') && !bracketed) "[$raw]:$port" else "$normalized:$port"
}

internal fun parseHostPort(value: String, defaultPort: Int): HostPort? {
    val trimmed = value.trim()
    if (trimmed.isEmpty() || defaultPort !in 1..65535) return null

    val atIndex = trimmed.lastIndexOf('@')
    val endpoint = if (atIndex >= 0) trimmed.substring(atIndex + 1) else trimmed

    if (endpoint.isEmpty() || endpoint.any { it.isWhitespace() || it.isISOControl() || it in "/\\?#" }) return null
    if (endpoint.count { it == '[' } != endpoint.count { it == ']' } ||
        endpoint.contains('[') != endpoint.startsWith('[')
    ) {
        return null
    }
    if (endpoint.startsWith("[") && endpoint.indexOf(']') > 0) {
        val close = endpoint.indexOf(']')
        val host = endpoint.substring(1, close)
        if (!isIpv6Literal(host)) return null
        val suffix = endpoint.substring(close + 1)
        if (suffix.isEmpty()) return HostPort(host, defaultPort)
        if (!suffix.startsWith(':')) return null
        return HostPort(host, parsePort(suffix.drop(1)) ?: return null)
    }

    // An unbracketed IPv6 literal has no unambiguous port separator.
    if (endpoint.count { it == ':' } > 1) return if (isIpv6Literal(endpoint)) HostPort(endpoint, defaultPort) else null
    if (endpoint.contains('[') || endpoint.contains(']') || endpoint.startsWith(':')) return null

    val colonIndex = endpoint.lastIndexOf(':')
    if (colonIndex <= 0) {
        return HostPort(host = endpoint, port = defaultPort)
    }
    if (colonIndex == endpoint.length - 1) return null

    val host = endpoint.substring(0, colonIndex)
    val port = parsePort(endpoint.substring(colonIndex + 1)) ?: return null
    return HostPort(host = host, port = port)
}

private fun parsePort(value: String): Int? = value.toIntOrNull()?.takeIf { it in 1..65535 }

internal data class PreconnectEntry(val id: String, val displayName: String, val host: String, val port: Int)

internal fun parsePreconnectEntry(raw: String, defaultPort: Int): PreconnectEntry? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null

    if (trimmed.startsWith("vnc://", ignoreCase = true)) {
        val hostPort =
            parseHostPort(trimmed.removePrefix("vnc://").removePrefix("VNC://"), 5900)
                ?: return null
        return PreconnectEntry(
            id = "vnc_${hostPort.host}",
            displayName = hostPort.host,
            host = hostPort.host,
            port = hostPort.port,
        )
    }

    if (trimmed.startsWith("[") || looksLikeBareIpv6(trimmed)) {
        val hostPort = parseHostPort(trimmed, defaultPort) ?: return null
        return PreconnectEntry(
            id = "preconnect_${hostPort.host}",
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
        val port = parsePort(parts.last()) ?: return null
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

private fun looksLikeBareIpv6(value: String): Boolean =
    value.contains(':') && value.all { it == ':' || it == '.' || it.isDigit() || it.lowercaseChar() in 'a'..'f' }

/** Validate literals locally; never perform DNS to decide whether text is IPv6. */
internal fun isIpv6Literal(value: String): Boolean {
    val address = value.substringBefore('%')
    if (value.contains('%') &&
        (
            value.count { it == '%' } != 1 ||
                value.substringAfter('%').isEmpty() ||
                value.substringAfter('%').any { !it.isLetterOrDigit() && it !in "_.-" }
            )
    ) {
        return false
    }
    val halves = address.split("::")
    if (halves.size > 2) return false
    val groups = halves.flatMap { if (it.isEmpty()) emptyList() else it.split(':') }
    var count = 0
    for ((index, group) in groups.withIndex()) {
        if (group.contains('.')) {
            val octets = group.split('.')
            if (index != groups.lastIndex ||
                octets.size != 4 ||
                octets.any { it.isEmpty() || it.any { c -> c !in '0'..'9' } || it.toIntOrNull() !in 0..255 }
            ) {
                return false
            }
            count += 2
        } else {
            if (group.isEmpty() || group.length > 4 || group.any { it.lowercaseChar() !in "0123456789abcdef" }) return false
            count++
        }
    }
    return if (halves.size == 2) count < 8 else count == 8
}
