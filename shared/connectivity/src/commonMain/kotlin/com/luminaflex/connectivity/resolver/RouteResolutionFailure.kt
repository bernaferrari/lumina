package com.luminaflex.connectivity.resolver

import com.luminaflex.connectivity.registry.HostRouteState

enum class RouteResolutionFailure {
    TAILSCALE_PEER_UNAVAILABLE,
    DIRECT_ROUTE_DISABLED,
    DIRECT_ENDPOINT_UNAVAILABLE,
}

/**
 * A route was not selected because its requested transport could not be established.
 * Callers can distinguish this from an empty cache or a failed session reachability
 * attempt without treating a stale endpoint as a successful downgrade.
 */
class RouteResolutionException(
    val hostId: String,
    val failure: RouteResolutionFailure,
    val state: HostRouteState,
) : IllegalStateException("Unable to resolve $hostId via the requested route: $failure")
