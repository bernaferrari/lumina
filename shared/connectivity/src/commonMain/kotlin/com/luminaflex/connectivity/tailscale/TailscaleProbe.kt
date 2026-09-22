package com.luminaflex.connectivity.tailscale

import org.koin.core.annotation.Singleton

data class TailscalePeer(val id: String, val hostName: String, val dnsName: String?, val tailscaleIp: String, val online: Boolean)

enum class TailscaleSetupState { CONNECTED, SIGN_IN_REQUIRED, STOPPED, NOT_INSTALLED, UNKNOWN }

data class TailscaleStatus(
    val available: Boolean,
    val localIp: String? = null,
    val peers: List<TailscalePeer> = emptyList(),
    val setupState: TailscaleSetupState = if (available) TailscaleSetupState.CONNECTED else TailscaleSetupState.UNKNOWN,
)

internal fun tailscaleSetupState(backendState: String?, connected: Boolean): TailscaleSetupState = when {
    connected -> TailscaleSetupState.CONNECTED
    backendState == "NeedsLogin" -> TailscaleSetupState.SIGN_IN_REQUIRED
    backendState == "Stopped" -> TailscaleSetupState.STOPPED
    else -> TailscaleSetupState.UNKNOWN
}

/** Tailscale's CGNAT IPv4 range and its stable IPv6 ULA prefix. */
internal fun isTailscaleAddress(value: String): Boolean {
    val address = value.trim().removePrefix("[").removeSuffix("]").substringBefore('%')
    val octets = address.split('.')
    if (octets.size == 4) {
        val numbers = octets.map { it.toIntOrNull() ?: return false }
        if (numbers.any { it !in 0..255 }) return false
        val first = numbers[0]
        val second = numbers[1]
        return first == 100 && second in 64..127
    }
    val lower = address.lowercase()
    if (!lower.startsWith("fd7a:115c:a1e0:")) return false
    return com.luminaflex.connectivity.util.isIpv6Literal(address)
}

internal fun chooseTailscaleAddress(addresses: Iterable<String>): String? =
    addresses
        .map { it.trim().removePrefix("[").removeSuffix("]").substringBefore('%') }
        .filter(::isTailscaleAddress)
        .sortedWith(compareByDescending<String> { it.contains('.') })
        .firstOrNull()

internal fun matchesTailscalePeer(peer: TailscalePeer, hostId: String): Boolean {
    val requested = hostId.trim().trimEnd('.').lowercase()
    return requested.isNotEmpty() &&
        listOf(peer.id, peer.hostName, peer.dnsName.orEmpty())
            .map { it.trim().trimEnd('.').lowercase() }
            .any { it == requested || (it.substringBefore('.') == requested && it.isNotEmpty()) }
}

internal fun isTailscaleDnsName(value: String): Boolean =
    value.trim().trimEnd('.').lowercase().endsWith(".ts.net") &&
        value.none { it.isWhitespace() || it == '/' || it == ':' }

@Singleton
expect class TailscaleProbe() {
    suspend fun status(): TailscaleStatus

    suspend fun resolvePeer(hostId: String): String?
}
