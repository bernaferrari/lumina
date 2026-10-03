package com.lumina.connectivity.registry

import com.lumina.domain.model.AuthenticatedReachability
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostPresenceOutcome
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.Platform
import com.lumina.domain.model.TransportType
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class HostRegistryPresenceTest {
    @Test fun nearbyRoutesAreBoundedAndSeparateFromSavedPresence() = runBlocking {
        val registry = HostRegistry()
        val saved = RegisteredHost("paired", "Omarchy", "100.107.85.3", 4434, Platform.LINUX, ConnectivityPath.PRECONNECT)
        registry.upsert(saved)
        val routes = (1..5).map { saved.copy(address = "192.168.1.$it", path = ConnectivityPath.MDNS) }
        registry.replaceNearbyRoutes(
            routes + routes.first() + saved + saved.copy(id = "vnc", path = ConnectivityPath.MDNS, transport = TransportType.VNC),
        )
        assertEquals(routes.take(3), registry.nearbyRoutesFor("paired"))
        assertTrue(registry.nearbyRoutesFor("vnc").isEmpty())
        assertEquals(saved, registry.get("paired"), "Route hints must not replace the saved host or claim reachability")
        registry.replaceNearbyRoutes(emptyList())
        assertTrue(registry.nearbyRoutesFor("paired").isEmpty())
        registry.replaceNearbyRoutes(routes)
        registry.remove("paired")
        assertTrue(registry.nearbyRoutesFor("paired").isEmpty())
    }

    @Test fun nearbyExcludesThisComputerButPreservesExplicitSelfConnections() = runBlocking {
        val registry = HostRegistry()
        val localAddress = "192.168.1.20"
        for ((id, path, address) in listOf(
            Triple("self-native", ConnectivityPath.MDNS, localAddress),
            Triple("self-vnc", ConnectivityPath.MDNS, localAddress),
            Triple("other-with-same-name", ConnectivityPath.MDNS, "192.168.1.21"),
            Triple("manual-self", ConnectivityPath.MANUAL, localAddress),
            Triple("preconnect-self", ConnectivityPath.PRECONNECT, localAddress),
        )) {
            registry.upsert(
                RegisteredHost(
                    id = id,
                    displayName = "My computer",
                    address = address,
                    port = 5900,
                    platform = Platform.MACOS,
                    path = path,
                    transport = if (id == "self-vnc") TransportType.VNC else TransportType.QUIC,
                ),
            )
        }
        val visible = registry.toRemoteHosts(
            discoveredIds = registry.snapshot().map { it.id }.toSet(),
            localAddresses = setOf(localAddress),
        )
        val expected = setOf("other-with-same-name", "manual-self", "preconnect-self")
        assertEquals(expected, visible.map { it.id }.toSet())
        // Failed/local-only scans retain cached endpoints, but must not reintroduce self.
        val cached = registry.toRemoteHosts(
            discoveredIds = emptySet(),
            preserveCachedEndpoints = true,
            localAddresses = setOf(localAddress),
        )
        assertEquals(expected, cached.map { it.id }.toSet())
        assertNotNull(registry.get("self-vnc"), "Endpoint remains resolvable for an explicit saved connection")
        assertEquals(
            5,
            registry.toRemoteHosts(
                discoveredIds = emptySet(),
                preserveCachedEndpoints = true,
                localAddresses = emptySet(),
            ).size,
            "Unavailable interface information must not hide computers",
        )
    }

    @Test fun cachedEndpointsAndDiscoverySightingsAreNotAuthenticatedReachability() = runBlocking {
        val registry = HostRegistry()
        for ((id, path) in listOf(
            "nearby" to ConnectivityPath.MDNS,
            "old" to ConnectivityPath.MDNS,
            "saved" to ConnectivityPath.PRECONNECT,
        )) {
            registry.upsert(
                RegisteredHost(
                    id,
                    id,
                    "192.168.1.10",
                    4433,
                    Platform.LINUX,
                    path,
                    routeState = if (id == "nearby") {
                        HostRouteState.observed(PresenceSource.MDNS)
                    } else {
                        HostRouteState.cached(path)
                    },
                ),
            )
        }
        val current = registry.toRemoteHosts(setOf("nearby", "saved"))
        assertEquals(setOf("nearby", "saved"), current.map { it.id }.toSet())
        val nearby = current.single { it.id == "nearby" }
        assertFalse(nearby.online)
        assertEquals(DiscoverySighting.MDNS, nearby.presence.discoverySighting)
        assertEquals(AuthenticatedReachability.UNKNOWN, nearby.presence.authenticatedReachability)
        assertEquals(HostPresenceOutcome.DISCOVERED, nearby.presence.outcome)
        assertEquals(HostRouteKind.LAN, nearby.presence.routeKind)
        assertFalse(current.single { it.id == "saved" }.online)
        assertEquals(HostPresenceOutcome.UNKNOWN, current.single { it.id == "saved" }.presence.outcome)
        assertNotNull(registry.get("old"), "Cached addresses remain available for manual connection")
        assertTrue(registry.toRemoteHosts(emptySet()).isEmpty())
    }

    @Test fun failedDiscoveryRetainsCachedEndpointsWithoutClaimingPresence() = runBlocking {
        val registry = HostRegistry()
        registry.upsert(
            RegisteredHost(
                id = "cached",
                displayName = "Cached",
                address = "192.168.1.20",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.MDNS,
            ),
        )

        registry.markDiscoveryFailure(emptySet())
        val retained = registry.toRemoteHosts(emptySet(), preserveCachedEndpoints = true)

        assertEquals(listOf("cached"), retained.map { it.id })
        assertFalse(retained.single().online)
        assertEquals(HostPresenceOutcome.UNKNOWN, retained.single().presence.outcome)
        assertEquals(HostRouteKind.LAN, retained.single().presence.routeKind)
        assertEquals(EndpointAvailability.CACHED, registry.get("cached")?.routeState?.endpointAvailability)
        assertEquals(PresenceSource.NONE, registry.get("cached")?.routeState?.presenceSource)
        assertEquals(PresenceState.UNKNOWN, registry.get("cached")?.routeState?.presence)
        assertEquals(RecoveryState.RETRY_DISCOVERY, registry.get("cached")?.routeState?.recovery)
    }

    @Test fun relayOfflineIsPresenceEvidenceNotEndpointLoss() = runBlocking {
        val registry = HostRegistry()
        registry.upsert(
            RegisteredHost(
                id = "relay-host",
                displayName = "Relay host",
                address = "https://relay.example",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.RELAY,
                routeState = HostRouteState.observed(PresenceSource.RELAY, present = false),
            ),
        )

        val hosts = registry.toRemoteHosts(setOf("relay-host"))
        val state = registry.get("relay-host")!!.routeState

        assertFalse(hosts.single().online)
        assertEquals(DiscoverySighting.NOT_SIGHTED, hosts.single().presence.discoverySighting)
        assertEquals(AuthenticatedReachability.UNKNOWN, hosts.single().presence.authenticatedReachability)
        assertEquals(HostPresenceOutcome.UNKNOWN, hosts.single().presence.outcome)
        assertEquals(HostRouteKind.PRODUCT_RELAY, hosts.single().presence.routeKind)
        assertEquals(EndpointAvailability.CACHED, state.endpointAvailability)
        assertEquals(PresenceSource.RELAY, state.presenceSource)
        assertEquals(PresenceState.ABSENT, state.presence)
    }

    @Test fun tailscalePeerPresenceIsSeparateFromCachedEndpointAvailability() = runBlocking {
        val registry = HostRegistry()
        registry.upsert(
            RegisteredHost(
                id = "tail-peer",
                displayName = "Tail peer",
                address = "100.107.85.3",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.TAILSCALE,
                routeState = HostRouteState.observed(PresenceSource.TAILSCALE, present = true),
            ),
        )

        val host = registry.toRemoteHosts(setOf("tail-peer")).single()
        val state = registry.get("tail-peer")!!.routeState

        assertFalse(host.online)
        assertEquals(DiscoverySighting.TAILNET_PEER, host.presence.discoverySighting)
        assertEquals(AuthenticatedReachability.UNKNOWN, host.presence.authenticatedReachability)
        assertEquals(HostPresenceOutcome.DISCOVERED, host.presence.outcome)
        assertEquals(HostRouteKind.TAILNET_UNKNOWN, host.presence.routeKind)
        assertEquals(EndpointAvailability.CACHED, state.endpointAvailability)
        assertEquals(PresenceSource.TAILSCALE, state.presenceSource)
        assertEquals(PresenceState.PRESENT, state.presence)
    }

    @Test fun tailnetCandidateIsPresenceThatAnAuthenticatedResultCanUpgrade() = runBlocking {
        val registry = HostRegistry()
        registry.upsert(
            RegisteredHost(
                id = "tail-candidate",
                displayName = "Tail candidate",
                address = "100.64.0.9",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.TAILSCALE,
                routeState = HostRouteState.observed(PresenceSource.TAILNET_CANDIDATE, present = true),
            ),
        )

        val entry = registry.get("tail-candidate")!!
        assertTrue(entry.isUnverifiedTailnetCandidate, "a bare peer sighting is not an endpoint claim")
        val host = registry.toRemoteHosts(setOf("tail-candidate")).single()
        assertEquals(DiscoverySighting.TAILNET_PEER, host.presence.discoverySighting)
        assertEquals(HostRouteKind.TAILNET_UNKNOWN, host.presence.routeKind)
        assertFalse(host.online)

        registry.markReachable("tail-candidate", verifiedAtEpochMs = 1_700_000_000_000L, routeKind = HostRouteKind.TAILNET_DIRECT)
        assertFalse(registry.get("tail-candidate")!!.isUnverifiedTailnetCandidate, "an authenticated result upgrades the candidate")
    }

    @Test fun reachabilityFailureHasBoundedRecoveryState() = runBlocking {
        val registry = HostRegistry()
        registry.upsert(RegisteredHost("host", "Host", "10.0.0.4", 4433, Platform.LINUX, ConnectivityPath.MDNS))

        registry.markReachable("host", verifiedAtEpochMs = 1_700_000_000_000L, routeKind = HostRouteKind.TAILNET_DIRECT)
        var host = registry.toRemoteHosts(setOf("host")).single()
        assertTrue(host.online)
        assertEquals(HostPresenceOutcome.AUTHENTICATED_REACHABLE, host.presence.outcome)
        assertEquals(AuthenticatedReachability.REACHABLE, host.presence.authenticatedReachability)
        assertEquals(1_700_000_000_000L, host.presence.lastVerifiedEpochMs)
        assertEquals(HostRouteKind.TAILNET_DIRECT, host.presence.routeKind)

        registry.markReachabilityFailure(
            "host",
            verifiedAtEpochMs = 1_700_000_001_000L,
            routeKind = HostRouteKind.TAILNET_RELAYED,
        )
        var state = registry.get("host")!!.routeState
        assertEquals(ReachabilityState.FAILED, state.reachability)
        assertEquals(RecoveryState.RETRY_ROUTE, state.recovery)
        host = registry.toRemoteHosts(setOf("host")).single()
        assertFalse(host.online)
        assertEquals(HostPresenceOutcome.OFFLINE, host.presence.outcome)
        assertEquals(AuthenticatedReachability.OFFLINE, host.presence.authenticatedReachability)
        assertEquals(1_700_000_001_000L, host.presence.lastVerifiedEpochMs)
        assertEquals(HostRouteKind.TAILNET_RELAYED, host.presence.routeKind)

        registry.markRecoveryFailure("host", verifiedAtEpochMs = 1_700_000_002_000L)
        state = registry.get("host")!!.routeState
        assertEquals(RecoveryState.FAILED, state.recovery)
        assertEquals(ReachabilityState.FAILED, state.reachability)
    }

    @Test fun discoveryRefreshPreservesLastAuthenticatedVerification() = runBlocking {
        val registry = HostRegistry()
        registry.upsert(RegisteredHost("host", "Host", "192.168.1.10", 4433, Platform.LINUX, ConnectivityPath.MDNS))
        registry.markReachable(
            id = "host",
            verifiedAtEpochMs = 1_700_000_000_000L,
            routeKind = HostRouteKind.TAILNET_DIRECT,
        )

        registry.upsert(
            RegisteredHost(
                id = "host",
                displayName = "Host",
                address = "192.168.1.11",
                port = 4433,
                platform = Platform.LINUX,
                path = ConnectivityPath.MDNS,
                routeState = HostRouteState.observed(PresenceSource.MDNS),
            ),
        )

        val host = registry.toRemoteHosts(setOf("host")).single()
        assertEquals(DiscoverySighting.MDNS, host.presence.discoverySighting)
        assertEquals(AuthenticatedReachability.REACHABLE, host.presence.authenticatedReachability)
        assertEquals(1_700_000_000_000L, host.presence.lastVerifiedEpochMs)
        assertEquals(HostRouteKind.LAN, host.presence.routeKind)
        assertTrue(host.online)
    }
}
