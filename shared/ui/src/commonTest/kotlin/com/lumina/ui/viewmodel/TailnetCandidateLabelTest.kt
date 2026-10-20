package com.lumina.ui.viewmodel

import com.lumina.domain.model.AuthenticatedReachability
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_android_phone
import com.lumina.ui.res.msg_linux_pc
import com.lumina.ui.res.msg_on_this_network
import com.lumina.ui.res.msg_on_your_tailnet
import com.lumina.ui.res.msg_over_tailscale
import com.lumina.ui.res.msg_tailscale_device
import com.lumina.ui.text.assertText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TailnetCandidateLabelTest {
    private fun host(path: ConnectivityPath, presence: HostPresence, address: String? = null) = RemoteHost(
        id = "peer",
        displayName = "peer",
        platform = Platform.LINUX,
        address = address,
        path = path,
        presence = presence,
    )

    @Test fun tailnetCandidateSaysWhereTheDeviceIsNotHowToReachIt() {
        val candidate = host(
            ConnectivityPath.TAILSCALE,
            HostPresence.discovered(DiscoverySighting.TAILNET_PEER, HostRouteKind.TAILNET_UNKNOWN),
            address = "100.64.0.2",
        )
        assertTrue(isTailnetCandidate(candidate))
        assertText(Res.string.msg_on_your_tailnet, connectivityPathLabel(candidate))
        assertTrue(isUnverifiedTailnetDevice(candidate))
        assertText(Res.string.msg_tailscale_device, friendlyPlatformLabel(candidate))
    }

    @Test fun verifiedTailnetEndpointKeepsTheRouteLabel() {
        val verified = host(
            ConnectivityPath.TAILSCALE,
            HostPresence(
                discoverySighting = DiscoverySighting.TAILNET_PEER,
                authenticatedReachability = AuthenticatedReachability.REACHABLE,
                lastVerifiedEpochMs = 1_700_000_000_000L,
                routeKind = HostRouteKind.TAILNET_DIRECT,
            ),
            address = "100.64.0.2",
        )
        assertFalse(isTailnetCandidate(verified))
        assertText(Res.string.msg_over_tailscale, connectivityPathLabel(verified))
        assertFalse(isUnverifiedTailnetDevice(verified))
        assertText(Res.string.msg_linux_pc, friendlyPlatformLabel(verified))
    }

    @Test fun previouslyVerifiedOfflineDeviceRetainsItsKnownPlatform() {
        val verified = host(
            ConnectivityPath.TAILSCALE,
            HostPresence.discovered(DiscoverySighting.TAILNET_PEER, HostRouteKind.TAILNET_UNKNOWN)
                .verifiedOffline(1_700_000_000_000L),
            address = "100.64.0.2",
        ).copy(platform = Platform.ANDROID)
        assertFalse(isUnverifiedTailnetDevice(verified))
        assertText(Res.string.msg_android_phone, friendlyPlatformLabel(verified))
    }

    @Test fun offlineUnverifiedPeerStillDoesNotClaimAPlatform() {
        val offline = host(
            ConnectivityPath.TAILSCALE,
            HostPresence(discoverySighting = DiscoverySighting.NOT_SIGHTED, routeKind = HostRouteKind.TAILNET_UNKNOWN),
        )
        assertTrue(isUnverifiedTailnetDevice(offline))
        assertText(Res.string.msg_tailscale_device, friendlyPlatformLabel(offline))
    }

    @Test fun otherPathsAreNeverCandidates() {
        val lan = host(ConnectivityPath.MDNS, HostPresence.discovered(DiscoverySighting.MDNS, HostRouteKind.LAN))
        assertFalse(isTailnetCandidate(lan))
        assertText(Res.string.msg_on_this_network, connectivityPathLabel(lan))
        assertText(Res.string.msg_linux_pc, friendlyPlatformLabel(lan))
    }
}
