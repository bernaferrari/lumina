package com.lumina.connectivity.tailscale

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
    return com.lumina.connectivity.util.isIpv6Literal(address)
}

internal fun chooseTailscaleAddress(addresses: Iterable<String>): String? = addresses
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

internal fun isTailscaleDnsName(value: String): Boolean = value.trim().trimEnd('.').lowercase().endsWith(".ts.net") &&
    value.none { it.isWhitespace() || it == '/' || it == ':' }

/**
 * Actionable diagnosis when a Tailscale-routed host could not be reached:
 * the local daemon already knows whether this device is on a tailnet at all,
 * and whether the wanted peer belongs to the one it is on — far more useful
 * than a bare TCP timeout ("wrong tailnet" vs "signed out" vs "peer
 * offline"). Null = nothing better to say than the generic failure.
 */
internal fun tailnetUnreachableDiagnosis(status: TailscaleStatus, hostIds: List<String>): String? {
    val wanted = hostIds.mapNotNull { bareHostForPeerMatching(it).takeIf { h -> h.isNotEmpty() } }
    if (!status.available) {
        return when (status.setupState) {
            TailscaleSetupState.NOT_INSTALLED ->
                "Tailscale isn't set up on this device — install it and join this computer's network to connect."

            TailscaleSetupState.SIGN_IN_REQUIRED ->
                "Tailscale is signed out on this device — sign in and connect to this computer's network."

            TailscaleSetupState.STOPPED ->
                "Tailscale is disconnected on this device — turn it on to reach this computer."

            // UNKNOWN means the daemon's state could not be read (an iOS
            // status stub, a desktop CLI that would not answer): no story is
            // better than a guessed one.
            else -> null
        }
    }
    if (wanted.isEmpty()) return null
    // No peer listing to reason with (platforms without a status API report
    // the interface but no peers): claiming "wrong tailnet" would be a guess.
    if (status.peers.isEmpty()) return null
    // The wanted host may be known by name OR by its tailnet IP (typed or
    // cached 100.x address, scheme and port included): an IP-identified peer
    // must not be misreported as "wrong tailnet" when it is merely offline or
    // the TCP probe was slow.
    val peer = status.peers.firstOrNull { peer ->
        wanted.any { id -> matchesTailscalePeer(peer, id) || peer.tailscaleIp.trim().lowercase() == id }
    }
    return when {
        peer == null ->
            "This computer isn't in the Tailscale network this device is connected to — switch to the right tailnet and try again."

        !peer.online -> "This computer is offline on the tailnet — it isn't connected to Tailscale right now."
        else -> null
    }
}

/** Bare host of an id that may carry a scheme, port, or path — for peer matching. */
internal fun bareHostForPeerMatching(id: String): String {
    val host = id.trim().removePrefix("[").removeSuffix("]").substringAfter("://").substringBefore('/')
    // Exactly one colon is a host:port pair; real IPv6 literals always have more.
    return if (host.count { it == ':' } == 1) host.substringBefore(':') else host
}

/**
 * [tailnetUnreachableDiagnosis] over this probe's live daemon status. Probe
 * failures stay silent (null); cancellation is rethrown so a cancelled
 * connect never surfaces as a connection failure.
 */
internal suspend fun TailscaleProbe.diagnoseUnreachableTailnet(hostIds: List<String>): String? = try {
    tailnetUnreachableDiagnosis(status(), hostIds)
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}

@Singleton
expect class TailscaleProbe() {
    suspend fun status(): TailscaleStatus

    suspend fun resolvePeer(hostId: String): String?
}
