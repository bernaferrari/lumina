package com.lumina.connectivity.util

import com.lumina.domain.model.ConnectivityPath
import kotlin.test.Test
import kotlin.test.assertEquals

class AuthenticatedEndpointPathTest {
    @Test fun authenticatedRouteOverridesStaleRequestedPathWithoutGuessingTailnetTransport() {
        assertEquals(ConnectivityPath.DIRECT_P2P, authenticatedEndpointPath("192.168.18.205:4434", ConnectivityPath.TAILSCALE))
        assertEquals(ConnectivityPath.TAILSCALE, authenticatedEndpointPath("100.107.85.3:4434", ConnectivityPath.MDNS))
        assertEquals(ConnectivityPath.TAILSCALE, authenticatedEndpointPath("[fd7a:115c:a1e0::1234]:4434", ConnectivityPath.MDNS))
        assertEquals(ConnectivityPath.DIRECT_P2P, authenticatedEndpointPath("[fe80::1234%en0]:4434", ConnectivityPath.PRECONNECT))
        assertEquals(ConnectivityPath.DIRECT_P2P, authenticatedEndpointPath("[febf::1234]:4434", ConnectivityPath.PRECONNECT))
        assertEquals(ConnectivityPath.MANUAL, authenticatedEndpointPath("[fc::1234]:4434", ConnectivityPath.MDNS))
        assertEquals(ConnectivityPath.MANUAL, authenticatedEndpointPath("203.0.113.2:4434", ConnectivityPath.MDNS))
        assertEquals(ConnectivityPath.MANUAL, authenticatedEndpointPath("127.0.0.1:4434", ConnectivityPath.MDNS))
    }

    @Test fun tunnelPolicyIsRetainedAndNonNativeAddressesAreRejected() {
        assertEquals(ConnectivityPath.WIREGUARD, authenticatedEndpointPath("10.1.2.3:4434", ConnectivityPath.WIREGUARD))
        assertEquals(ConnectivityPath.RELAY, authenticatedEndpointPath("10.1.2.3:4434", ConnectivityPath.RELAY))
        for (endpoint in listOf("box.local:4434", "vnc://192.168.0.1:5900", "user@100.107.85.3:4434", "999.1.2.3:4434", "100.107.85.3:0")) {
            assertEquals(null, authenticatedEndpointPath(endpoint, ConnectivityPath.TAILSCALE))
        }
    }
}
