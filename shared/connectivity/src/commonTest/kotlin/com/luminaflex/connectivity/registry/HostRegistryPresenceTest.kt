package com.luminaflex.connectivity.registry

import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.Platform
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class HostRegistryPresenceTest {
    @Test fun cachedEndpointsAreNotCurrentPresence() = runBlocking {
        val registry = HostRegistry()
        for ((id, path) in listOf("nearby" to ConnectivityPath.MDNS, "old" to ConnectivityPath.MDNS, "saved" to ConnectivityPath.PRECONNECT)) {
            registry.upsert(RegisteredHost(id, id, "192.168.1.10", 4433, Platform.LINUX, path))
        }
        val current = registry.toRemoteHosts(setOf("nearby", "saved"))
        assertEquals(setOf("nearby", "saved"), current.map { it.id }.toSet())
        assertTrue(current.single { it.id == "nearby" }.online)
        assertFalse(current.single { it.id == "saved" }.online)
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

        assertTrue(host.online)
        assertEquals(EndpointAvailability.CACHED, state.endpointAvailability)
        assertEquals(PresenceSource.TAILSCALE, state.presenceSource)
        assertEquals(PresenceState.PRESENT, state.presence)
    }

    @Test fun reachabilityFailureHasBoundedRecoveryState() = runBlocking {
        val registry = HostRegistry()
        registry.upsert(RegisteredHost("host", "Host", "10.0.0.4", 4433, Platform.LINUX, ConnectivityPath.MDNS))

        registry.markReachabilityFailure("host")
        var state = registry.get("host")!!.routeState
        assertEquals(ReachabilityState.FAILED, state.reachability)
        assertEquals(RecoveryState.RETRY_ROUTE, state.recovery)

        registry.markRecoveryFailure("host")
        state = registry.get("host")!!.routeState
        assertEquals(RecoveryState.FAILED, state.recovery)
        assertEquals(PresenceState.PRESENT, state.presence)
    }
}
