package com.lumina.ui.viewmodel.home

import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.ui.viewmodel.HomeState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class HomeHostListsTest {
    @Test
    fun unauthenticatedMdnsSightingIsNearbyWithoutBeingDuplicatedAsSaved() {
        val nearby = RemoteHost(
            "vnc://192.0.2.10:5900",
            "Mac",
            Platform.MACOS,
            presence = HostPresence.discovered(DiscoverySighting.MDNS, HostRouteKind.LAN),
        )
        val saved = RemoteHost("saved", "Saved", Platform.LINUX)
        val first = HomeState().withDiscoveredHosts(listOf(nearby, saved))
        val repeated = first.withDiscoveredHosts(listOf(nearby, saved))
        assertFalse(nearby.online)
        assertEquals(listOf(nearby), repeated.hosts)
        assertEquals(listOf(nearby), repeated.nearbyHosts)
        assertEquals(listOf(saved), repeated.savedHosts)
    }

    @Test
    fun reachabilityChangesNeverPutOneHostInBothHomeSections() {
        val online = RemoteHost("host", "Host", Platform.LINUX, online = true)
        val first = HomeState().withDiscoveredHosts(listOf(online))
        assertEquals(listOf(online), first.hosts)
        assertEquals(emptyList(), first.savedHosts)
        val offline = online.copy(online = false)
        val next = first.withDiscoveredHosts(listOf(offline))
        assertEquals(emptyList(), next.hosts)
        assertEquals(listOf(offline), next.savedHosts)
    }
}
