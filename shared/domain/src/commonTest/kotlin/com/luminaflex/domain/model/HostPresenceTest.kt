package com.luminaflex.domain.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HostPresenceTest {
    @Test
    fun unknownDoesNotAcquirePresenceFromAConfiguredRoute() {
        val presence = HostPresence.unknown(routeKind = HostRouteKind.TAILNET_UNKNOWN)

        assertEquals(HostPresenceOutcome.UNKNOWN, presence.outcome)
        assertEquals(AuthenticatedReachability.UNKNOWN, presence.authenticatedReachability)
        assertEquals(HostRouteKind.TAILNET_UNKNOWN, presence.routeKind)
        assertEquals(null, presence.lastVerifiedEpochMs)
    }

    @Test
    fun discoverySightingNeverSetsAuthenticatedReachabilityOrVerificationTime() {
        val presence = HostPresence.discovered(
            sighting = DiscoverySighting.MDNS,
            routeKind = HostRouteKind.LAN,
        )

        assertEquals(HostPresenceOutcome.DISCOVERED, presence.outcome)
        assertEquals(AuthenticatedReachability.UNKNOWN, presence.authenticatedReachability)
        assertEquals(null, presence.lastVerifiedEpochMs)
        assertEquals(HostRouteKind.LAN, presence.routeKind)
    }

    @Test
    fun authenticatedResultsAreExplicitAndCanChangeRoute() {
        val reachable = HostPresence.discovered(
            sighting = DiscoverySighting.TAILNET_PEER,
            routeKind = HostRouteKind.TAILNET_UNKNOWN,
        ).verifiedReachable(
            verifiedAtEpochMs = 1_700_000_000_000L,
            routeKind = HostRouteKind.TAILNET_DIRECT,
        )
        val offline = reachable.verifiedOffline(
            verifiedAtEpochMs = 1_700_000_001_000L,
            routeKind = HostRouteKind.TAILNET_RELAYED,
        )

        assertEquals(HostPresenceOutcome.AUTHENTICATED_REACHABLE, reachable.outcome)
        assertEquals(AuthenticatedReachability.REACHABLE, reachable.authenticatedReachability)
        assertEquals(1_700_000_000_000L, reachable.lastVerifiedEpochMs)
        assertEquals(HostRouteKind.TAILNET_DIRECT, reachable.routeKind)

        assertEquals(HostPresenceOutcome.OFFLINE, offline.outcome)
        assertEquals(AuthenticatedReachability.OFFLINE, offline.authenticatedReachability)
        assertEquals(1_700_000_001_000L, offline.lastVerifiedEpochMs)
        assertEquals(HostRouteKind.TAILNET_RELAYED, offline.routeKind)
        assertEquals(DiscoverySighting.TAILNET_PEER, offline.discoverySighting)
    }

    @Test
    fun discoveryRefreshDoesNotEraseAuthenticatedEvidence() {
        val verified = HostPresence.unknown()
            .verifiedReachable(
                verifiedAtEpochMs = 1_700_000_000_000L,
                routeKind = HostRouteKind.TAILNET_DIRECT,
            )

        val refreshed = verified.asDiscovery(
            sighting = DiscoverySighting.MDNS,
            routeKind = HostRouteKind.LAN,
        )

        assertEquals(DiscoverySighting.MDNS, refreshed.discoverySighting)
        assertEquals(AuthenticatedReachability.REACHABLE, refreshed.authenticatedReachability)
        assertEquals(HostPresenceOutcome.AUTHENTICATED_REACHABLE, refreshed.outcome)
        assertEquals(1_700_000_000_000L, refreshed.lastVerifiedEpochMs)
        assertEquals(HostRouteKind.LAN, refreshed.routeKind)
    }

    @Test
    fun verificationTimeCannotBeNegative() {
        assertFailsWith<IllegalArgumentException> {
            HostPresence(lastVerifiedEpochMs = -1L)
        }
    }
}
