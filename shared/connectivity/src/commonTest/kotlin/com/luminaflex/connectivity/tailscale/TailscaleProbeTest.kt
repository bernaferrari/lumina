package com.luminaflex.connectivity.tailscale

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TailscaleProbeTest {
    @kotlin.test.Test fun setupStatusDoesNotConfuseSignInAndUnknownFailures() {
        kotlin.test.assertEquals(TailscaleSetupState.CONNECTED, tailscaleSetupState("Running", true))
        kotlin.test.assertEquals(TailscaleSetupState.SIGN_IN_REQUIRED, tailscaleSetupState("NeedsLogin", false))
        kotlin.test.assertEquals(TailscaleSetupState.STOPPED, tailscaleSetupState("Stopped", false))
        kotlin.test.assertEquals(TailscaleSetupState.UNKNOWN, tailscaleSetupState(null, false))
        kotlin.test.assertEquals(TailscaleSetupState.UNKNOWN, tailscaleSetupState("Starting", false))
    }

    @Test
    fun recognizesOnlyTailscaleAddressRanges() {
        assertTrue(isTailscaleAddress("100.64.0.1"))
        assertTrue(isTailscaleAddress("100.127.255.254"))
        assertTrue(isTailscaleAddress("fd7a:115c:a1e0::9d2b:5504"))
        assertFalse(isTailscaleAddress("100.63.255.255"))
        assertFalse(isTailscaleAddress("100.128.0.1"))
        assertFalse(isTailscaleAddress("10.0.0.1"))
        assertFalse(isTailscaleAddress("fd7a:115c:a1e0:garbage"))
        assertFalse(isTailscaleAddress("fd7a:115c:a1e0::1::2"))
        assertFalse(isTailscaleAddress("fd7a:115c:a1e0:0:0:0:0:0:1"))
    }

    @Test
    fun prefersIpv4ButSupportsIpv6OnlyPeers() {
        assertEquals("100.107.85.3", chooseTailscaleAddress(listOf("fd7a:115c:a1e0::1", "100.107.85.3")))
        assertEquals("fd7a:115c:a1e0::1", chooseTailscaleAddress(listOf("fd7a:115c:a1e0::1")))
        assertNull(chooseTailscaleAddress(listOf("192.168.1.2")))
    }

    @Test
    fun matchesExactNamesAndMagicDnsShortNames() {
        val peer = TailscalePeer("node-id", "omarchy", "omarchy.taila4f1b9.ts.net.", "100.107.85.3", true)
        assertTrue(matchesTailscalePeer(peer, "omarchy"))
        assertTrue(matchesTailscalePeer(peer, "OMARCHY.TAILA4F1B9.TS.NET"))
        assertFalse(matchesTailscalePeer(peer, "my-omarchy"))
        assertTrue(isTailscaleDnsName("omarchy.taila4f1b9.ts.net."))
        assertFalse(isTailscaleDnsName("example.com"))
    }
}
