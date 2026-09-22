package com.luminaflex.ui.viewmodel.home

import com.luminaflex.domain.model.DiscoverySighting
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.ui.viewmodel.HomeState

/** A local sighting is not authenticated reachability, but still belongs in Nearby. */
internal fun HomeState.withDiscoveredHosts(entries: List<RemoteHost>): HomeState {
    val hosts = entries.distinctBy { it.id }
    val (visible, saved) = hosts.partition {
        it.online || it.presence.discoverySighting == DiscoverySighting.MDNS
    }
    return copy(
        hosts = visible,
        nearbyHosts = hosts.filter { it.presence.discoverySighting == DiscoverySighting.MDNS },
        savedHosts = saved.sortedByDescending { it.lastSeen.orEmpty() },
    )
}
