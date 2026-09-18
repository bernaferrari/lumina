package com.luminaflex.connectivity.registry

import com.luminaflex.domain.model.ConnectivityPath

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
) {
    val isAuthoritativelyPresent: Boolean
        get() = presence == PresenceState.PRESENT && presenceSource != PresenceSource.NONE

    companion object {
        fun cached(path: ConnectivityPath): HostRouteState = when (path) {
            ConnectivityPath.MDNS -> observed(PresenceSource.MDNS)
            ConnectivityPath.TAILSCALE -> observed(PresenceSource.TAILSCALE)
            ConnectivityPath.RELAY -> observed(PresenceSource.RELAY)
            ConnectivityPath.PRECONNECT,
            ConnectivityPath.MANUAL,
            ConnectivityPath.DIRECT_P2P,
            ConnectivityPath.WIREGUARD,
            -> HostRouteState(
                endpointAvailability = EndpointAvailability.CACHED,
                presenceSource = PresenceSource.NONE,
                presence = PresenceState.UNKNOWN,
            )
        }

        fun observed(source: PresenceSource, present: Boolean = true): HostRouteState = HostRouteState(
            endpointAvailability = EndpointAvailability.CACHED,
            presenceSource = source,
            presence = if (present) PresenceState.PRESENT else PresenceState.ABSENT,
        )
    }
}
