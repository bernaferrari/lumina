package com.lumina.connectivity.resolver

import com.lumina.connectivity.registry.HostRouteState

enum class RouteResolutionFailure {
    TAILSCALE_PEER_UNAVAILABLE,
    DIRECT_ROUTE_DISABLED,
    DIRECT_ENDPOINT_UNAVAILABLE,
}

/**
 * A route was not selected because its requested transport could not be established.
 * Callers can distinguish this from an empty cache or a failed session reachability
 * attempt without treating a stale endpoint as a successful downgrade.
 *
 * [detail] carries an actionable diagnosis when the cause is known precisely
 * (e.g. "Tailscale signed out on this device", "this computer isn't in the
 * tailnet this device is on") — user-facing copy that outranks a generic
 * "couldn't connect / timed out".
 */
class RouteResolutionException(
    val hostId: String,
    val failure: RouteResolutionFailure,
    val state: HostRouteState,
    val detail: String? = null,
) : IllegalStateException(
    "Unable to resolve $hostId via the requested route: $failure" + (detail?.let { " — $it" } ?: ""),
)
