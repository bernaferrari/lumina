package com.lumina.ui.viewmodel

import com.lumina.domain.model.AuthenticatedReachability
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.VncMachine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HomeComputerListTest {
    private fun lumina(id: String, online: Boolean = false, presence: HostPresence = HostPresence.unknown(), address: String? = null) =
        RemoteHost(
            id = id,
            displayName = id,
            platform = Platform.LINUX,
            online = online,
            address = address,
            presence = presence,
        )

    private fun sunshine(address: String) = RemoteHost(
        id = "sunshine://$address",
        displayName = address,
        platform = Platform.LINUX,
        address = address,
    )

    @Test fun homeOrderIsTheSavedOrderRegardlessOfAvailability() {
        val offline = lumina("offline", online = false)
        val online = lumina("online", online = true)
        val computers = homeComputers(HomeState(hosts = listOf(offline, online)))
        assertEquals(listOf("offline", "online"), computers.map { it.id })
    }

    @Test fun machineEndpointsShowOnceAsTheirMachine() {
        val twin = lumina("vnc://192.168.1.20:5900", address = "192.168.1.20")
        val state = HomeState(
            hosts = listOf(twin),
            vncMachines = listOf(VncMachine(id = "mini", name = "Mac mini", host = "192.168.1.20")),
        )
        // The machine row owns that computer; the host list carries no duplicate.
        assertEquals(emptyList(), homeComputers(state))
    }

    @Test fun provenLuminaRecordHidesItsSunshineTwin() {
        val reachable =
            lumina(
                "lumina-1",
                presence = HostPresence(authenticatedReachability = AuthenticatedReachability.REACHABLE, lastVerifiedEpochMs = 1_000),
                address = "192.168.1.5",
            )
        val twin = sunshine("192.168.1.5")
        assertEquals(
            listOf("lumina-1"),
            homeComputers(HomeState(hosts = listOf(reachable, twin))).map { it.id },
        )
        val online = lumina("lumina-2", online = true, address = "192.168.1.6")
        assertEquals(
            listOf("lumina-2"),
            homeComputers(HomeState(hosts = listOf(online, sunshine("192.168.1.6")))).map { it.id },
        )
    }

    @Test fun unprovenLuminaRecordKeepsBothEntries() {
        val discoveredOnly = lumina(
            "lumina-1",
            presence = HostPresence(discoverySighting = DiscoverySighting.MDNS),
            address = "192.168.1.5",
        )
        val twin = sunshine("192.168.1.5")
        assertEquals(
            listOf("lumina-1", twin.id),
            homeComputers(HomeState(hosts = listOf(discoveredOnly, twin))).map { it.id },
        )
        val offline = lumina(
            "lumina-2",
            presence = HostPresence(authenticatedReachability = AuthenticatedReachability.OFFLINE, lastVerifiedEpochMs = 1_000),
            address = "192.168.1.6",
        )
        assertEquals(
            listOf("lumina-2", "sunshine://192.168.1.6"),
            homeComputers(HomeState(hosts = listOf(offline, sunshine("192.168.1.6")))).map { it.id },
        )
    }

    @Test fun shadowingRuleCoversOnlyProvenRecords() {
        assertTrue(luminaShadowsSunshineTwin(lumina("a", online = true)))
        assertTrue(
            luminaShadowsSunshineTwin(
                lumina(
                    "b",
                    presence = HostPresence(authenticatedReachability = AuthenticatedReachability.REACHABLE, lastVerifiedEpochMs = 1_000),
                ),
            ),
        )
        assertFalse(luminaShadowsSunshineTwin(lumina("c")))
        assertFalse(
            luminaShadowsSunshineTwin(
                lumina("d", presence = HostPresence(discoverySighting = DiscoverySighting.MDNS)),
            ),
        )
        assertFalse(
            luminaShadowsSunshineTwin(
                lumina(
                    "e",
                    presence = HostPresence(authenticatedReachability = AuthenticatedReachability.OFFLINE, lastVerifiedEpochMs = 1_000),
                ),
            ),
        )
    }

    @Test fun twinMatchingIgnoresAddressCase() {
        val reachable = lumina("lumina-1", online = true, address = "192.168.1.7")
        val twin = sunshine("192.168.1.7")
        assertEquals(
            listOf("lumina-1"),
            homeComputers(HomeState(savedHosts = listOf(reachable), hosts = listOf(twin))).map { it.id },
        )
    }

    @Test fun savedHostsFollowHostsWithoutResorting() {
        val savedOlder = lumina("saved-a", address = "192.168.1.8")
        val savedNewer = lumina("saved-b", address = "192.168.1.9")
        val live = lumina("live", online = true)
        assertEquals(
            listOf("live", "saved-a", "saved-b"),
            homeComputers(
                HomeState(hosts = listOf(live), savedHosts = listOf(savedOlder, savedNewer)),
            ).map { it.id },
        )
    }

    @Test fun rdpMachinesShadowTheirEndpointRecordsToo() {
        val twin = lumina("rdp://10.0.0.4:3389", address = "10.0.0.4")
        val state = HomeState(
            hosts = listOf(twin),
            rdpMachines = listOf(RdpMachine(id = "win", name = "Windows box", host = "10.0.0.4", username = "user")),
        )
        assertEquals(emptyList(), homeComputers(state))
    }

    private fun named(id: String, name: String, online: Boolean = false, lastSeen: String? = null) =
        RemoteHost(id = id, displayName = name, platform = Platform.LINUX, online = online, lastSeen = lastSeen)

    @Test fun reachableComputerDoesNotHideOtherComputersWithTheSameName() {
        val old = named("cert_old", "Omarchy", lastSeen = "2026-10-01")
        val route = named("sunshine://100.1.1.1", "omarchy")
        val current = named("cert_new", "Omarchy", online = true)
        assertEquals(
            listOf("cert_old", route.id, "cert_new"),
            homeComputers(HomeState(hosts = listOf(old, route, current))).map { it.id },
        )
    }

    @Test fun allSavedComputersWithTheSameNameRemainVisibleOffline() {
        val older = named("a", "Omarchy", lastSeen = "2026-09-01")
        val newer = named("b", "Omarchy", lastSeen = "2026-10-01")
        assertEquals(listOf("a", "b"), homeComputers(HomeState(savedHosts = listOf(older, newer))).map { it.id })
    }

    @Test fun twoReachableComputersWithOneNameBothShow() {
        val first = named("a", "Laptop", online = true)
        val second = named("b", "Laptop", online = true)
        val other = RemoteHost(id = "c", displayName = "Laptop", platform = Platform.MACOS)
        assertEquals(listOf("a", "b", "c"), homeComputers(HomeState(hosts = listOf(first, second, other))).map { it.id })
    }
}
