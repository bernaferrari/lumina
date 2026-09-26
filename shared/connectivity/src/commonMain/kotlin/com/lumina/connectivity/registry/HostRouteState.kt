package com.lumina.connectivity.registry

import com.lumina.domain.model.AuthenticatedReachability
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.toHostRouteKind

/** Whether a connection address is available locally, independent of presence. */
enum class EndpointAvailability {
    NONE,
    CACHED,
}

/** The source that can make a presence claim for a host. */
enum class PresenceSource {
    NONE,
    MDNS,
    TAILSCALE,

    /**
     * A bare tailnet peer listing: the device is present in the tailnet, but
     * nothing was verified about a Lumina endpoint there. Presence only —
     * never a usable address claim until an authenticated result upgrades it.
     */
    TAILNET_CANDIDATE,
    RELAY,
}

/** Presence is deliberately separate from having an endpoint in the cache. */
enum class PresenceState {
    UNKNOWN,
    PRESENT,
    ABSENT,
}

/** A failed connection attempt must not be reported as absence from discovery. */
enum class ReachabilityState {
    UNKNOWN,
    REACHABLE,
    FAILED,
}

/** Bounded recovery states keep retryable failures actionable without inventing presence. */
enum class RecoveryState {
    NONE,
    RETRY_ROUTE,
    RETRY_DISCOVERY,
    FAILED,
}

data class HostRouteState(
    val endpointAvailability: EndpointAvailability,
    val presenceSource: PresenceSource,
    val presence: PresenceState,
    val reachability: ReachabilityState = ReachabilityState.UNKNOWN,
    val recovery: RecoveryState = RecoveryState.NONE,
    /** Epoch time supplied by the authenticated probe/connection result. */
    val lastVerifiedEpochMs: Long? = null,
    /** Explicit route family; never inferred from discovery alone. */
    val routeKind: HostRouteKind = HostRouteKind.UNKNOWN,
) {
    /** Legacy discovery-only predicate; it is not authenticated reachability. */
    val isAuthoritativelyPresent: Boolean
        get() = presence == PresenceState.PRESENT && presenceSource != PresenceSource.NONE

    val hasDiscoverySighting: Boolean
        get() = isAuthoritativelyPresent

    /** Domain representation used at the [com.lumina.domain.model.RemoteHost] seam. */
    val typedPresence: HostPresence
        get() = HostPresence(
            discoverySighting = when {
                presenceSource == PresenceSource.NONE -> DiscoverySighting.NONE
                presence == PresenceState.PRESENT -> presenceSource.toDiscoverySighting()
                presence == PresenceState.ABSENT -> DiscoverySighting.NOT_SIGHTED
                else -> DiscoverySighting.NONE
            },
            authenticatedReachability = reachability.toAuthenticatedReachability(),
            lastVerifiedEpochMs = lastVerifiedEpochMs,
            routeKind = routeKind,
        )

    companion object {
        fun cached(path: ConnectivityPath): HostRouteState = when (path) {
            ConnectivityPath.MDNS -> cachedOnly(path)
            ConnectivityPath.TAILSCALE -> cachedOnly(path)
            ConnectivityPath.RELAY -> cachedOnly(path)
            ConnectivityPath.PRECONNECT,
            ConnectivityPath.MANUAL,
            ConnectivityPath.DIRECT_P2P,
            ConnectivityPath.WIREGUARD,
            -> cachedOnly(path)
        }

        fun observed(source: PresenceSource, present: Boolean = true): HostRouteState = HostRouteState(
            endpointAvailability = EndpointAvailability.CACHED,
            presenceSource = source,
            presence = if (present) PresenceState.PRESENT else PresenceState.ABSENT,
            routeKind = source.toHostRouteKind(),
        )

        private fun cachedOnly(path: ConnectivityPath): HostRouteState = HostRouteState(
            endpointAvailability = EndpointAvailability.CACHED,
            presenceSource = PresenceSource.NONE,
            presence = PresenceState.UNKNOWN,
            routeKind = path.toHostRouteKind(),
        )
    }
}

private fun PresenceSource.toDiscoverySighting(): DiscoverySighting = when (this) {
    PresenceSource.NONE -> DiscoverySighting.NONE
    PresenceSource.MDNS -> DiscoverySighting.MDNS
    PresenceSource.TAILSCALE,
    PresenceSource.TAILNET_CANDIDATE,
    -> DiscoverySighting.TAILNET_PEER
    PresenceSource.RELAY -> DiscoverySighting.PRODUCT_RELAY
}

private fun PresenceSource.toHostRouteKind(): HostRouteKind = when (this) {
    PresenceSource.NONE -> HostRouteKind.UNKNOWN
    PresenceSource.MDNS -> HostRouteKind.LAN
    PresenceSource.TAILSCALE,
    PresenceSource.TAILNET_CANDIDATE,
    -> HostRouteKind.TAILNET_UNKNOWN
    PresenceSource.RELAY -> HostRouteKind.PRODUCT_RELAY
}

private fun ReachabilityState.toAuthenticatedReachability(): AuthenticatedReachability = when (this) {
    ReachabilityState.UNKNOWN -> AuthenticatedReachability.UNKNOWN
    ReachabilityState.REACHABLE -> AuthenticatedReachability.REACHABLE
    ReachabilityState.FAILED -> AuthenticatedReachability.OFFLINE
}
