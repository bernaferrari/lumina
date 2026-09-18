package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

/**
 * A non-authenticated observation made by a discovery mechanism.
 *
 * A sighting only says that something advertised or appeared in a discovery
 * source. It does not say that the Lumina service accepted a connection.
 */
@Serializable
enum class DiscoverySighting {
    NONE,
    NOT_SIGHTED,
    MDNS,
    TAILNET_PEER,
    PRODUCT_RELAY,
}

/** The latest authenticated result for the Lumina service on a host. */
@Serializable
enum class AuthenticatedReachability {
    UNKNOWN,
    REACHABLE,
    OFFLINE,
}

/**
 * The route family associated with the latest observation or verified result.
 * Tailscale does not expose direct-vs-relayed transport in the current probe,
 * so [TAILNET_UNKNOWN] is intentionally more honest than guessing.
 */
@Serializable
enum class HostRouteKind {
    UNKNOWN,
    LAN,
    TAILNET_DIRECT,
    TAILNET_RELAYED,
    TAILNET_UNKNOWN,
    PRODUCT_RELAY,
    MANUAL,
    WIREGUARD,
}

/** The user-facing interpretation of the two independent observations. */
@Serializable
enum class HostPresenceOutcome {
    UNKNOWN,
    DISCOVERED,
    AUTHENTICATED_REACHABLE,
    OFFLINE,
}

/**
 * Presence is deliberately not a boolean.
 *
 * [discoverySighting] and [authenticatedReachability] are independent: mDNS,
 * a tailnet peer, or a relay listing cannot upgrade reachability. The
 * timestamp is set only by an authenticated result, never by discovery.
 */
@Serializable
data class HostPresence(
    val discoverySighting: DiscoverySighting = DiscoverySighting.NONE,
    val authenticatedReachability: AuthenticatedReachability = AuthenticatedReachability.UNKNOWN,
    val lastVerifiedEpochMs: Long? = null,
    val routeKind: HostRouteKind = HostRouteKind.UNKNOWN,
) {
    init {
        require(lastVerifiedEpochMs == null || lastVerifiedEpochMs >= 0) {
            "lastVerifiedEpochMs must be null or non-negative"
        }
        require(
            authenticatedReachability == AuthenticatedReachability.UNKNOWN ||
                lastVerifiedEpochMs != null,
        ) {
            "an authenticated result requires lastVerifiedEpochMs"
        }
    }

    val outcome: HostPresenceOutcome
        get() = when (authenticatedReachability) {
            AuthenticatedReachability.REACHABLE -> HostPresenceOutcome.AUTHENTICATED_REACHABLE
            AuthenticatedReachability.OFFLINE -> HostPresenceOutcome.OFFLINE
            AuthenticatedReachability.UNKNOWN ->
                if (discoverySighting == DiscoverySighting.NONE ||
                    discoverySighting == DiscoverySighting.NOT_SIGHTED
                ) {
                    HostPresenceOutcome.UNKNOWN
                } else {
                    HostPresenceOutcome.DISCOVERED
                }
        }

    val isReachable: Boolean
        get() = authenticatedReachability == AuthenticatedReachability.REACHABLE

    val isAuthenticatedReachable: Boolean
        get() = isReachable

    /** A discovery update must not manufacture or erase an authenticated result. */
    fun asDiscovery(sighting: DiscoverySighting, routeKind: HostRouteKind): HostPresence = copy(
        discoverySighting = sighting,
        routeKind = routeKind,
    )

    fun verifiedReachable(verifiedAtEpochMs: Long, routeKind: HostRouteKind = this.routeKind): HostPresence = copy(
        authenticatedReachability = AuthenticatedReachability.REACHABLE,
        lastVerifiedEpochMs = verifiedAtEpochMs,
        routeKind = routeKind,
    )

    fun verifiedOffline(verifiedAtEpochMs: Long, routeKind: HostRouteKind = this.routeKind): HostPresence = copy(
        authenticatedReachability = AuthenticatedReachability.OFFLINE,
        lastVerifiedEpochMs = verifiedAtEpochMs,
        routeKind = routeKind,
    )

    companion object {
        fun unknown(routeKind: HostRouteKind = HostRouteKind.UNKNOWN, lastVerifiedEpochMs: Long? = null): HostPresence =
            HostPresence(routeKind = routeKind, lastVerifiedEpochMs = lastVerifiedEpochMs)

        fun discovered(sighting: DiscoverySighting, routeKind: HostRouteKind): HostPresence =
            HostPresence(discoverySighting = sighting, routeKind = routeKind)
    }
}

/** Map the transport/path vocabulary to the route vocabulary used by presence. */
fun ConnectivityPath.toHostRouteKind(): HostRouteKind = when (this) {
    ConnectivityPath.MDNS,
    ConnectivityPath.DIRECT_P2P,
    -> HostRouteKind.LAN
    ConnectivityPath.TAILSCALE -> HostRouteKind.TAILNET_UNKNOWN
    ConnectivityPath.RELAY -> HostRouteKind.PRODUCT_RELAY
    ConnectivityPath.WIREGUARD -> HostRouteKind.WIREGUARD
    ConnectivityPath.MANUAL,
    ConnectivityPath.PRECONNECT,
    -> HostRouteKind.MANUAL
}
