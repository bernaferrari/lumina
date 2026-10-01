package com.lumina.connectivity.tailscale

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

    @Test
    fun unreachableDiagnosisNamesTheSetupStateWhenNotOnATailnet() {
        val host = listOf("omarchy")

        assertEquals(
            "Tailscale isn't set up on this device — install it and join this computer's network to connect.",
            tailnetUnreachableDiagnosis(TailscaleStatus(available = false, setupState = TailscaleSetupState.NOT_INSTALLED), host),
        )
        assertEquals(
            "Tailscale is signed out on this device — sign in and connect to this computer's network.",
            tailnetUnreachableDiagnosis(TailscaleStatus(available = false, setupState = TailscaleSetupState.SIGN_IN_REQUIRED), host),
        )
        assertEquals(
            "Tailscale is disconnected on this device — turn it on to reach this computer.",
            tailnetUnreachableDiagnosis(TailscaleStatus(available = false, setupState = TailscaleSetupState.STOPPED), host),
        )
        // An unreadable state (iOS status stub, silent CLI) guesses nothing.
        assertNull(tailnetUnreachableDiagnosis(TailscaleStatus(available = false, setupState = TailscaleSetupState.UNKNOWN), host))

        // A platform that reports the interface but no peer listing (Android)
        // never claims "wrong tailnet" — there is nothing to reason with.
        assertNull(
            tailnetUnreachableDiagnosis(TailscaleStatus(available = true, localIp = "100.64.0.1", peers = emptyList()), host),
        )
    }

    @Test
    fun unreachableDiagnosisDistinguishesWrongTailnetFromOfflinePeer() {
        // Connected to A tailnet, but the wanted computer is not in it.
        val wrongTailnet = TailscaleStatus(
            available = true,
            localIp = "100.64.0.1",
            peers = listOf(TailscalePeer("other-id", "other", "other.taila4f1b9.ts.net", "100.64.0.9", true)),
        )
        assertEquals(
            "This computer isn't in the Tailscale network this device is connected to — switch to the right tailnet and try again.",
            tailnetUnreachableDiagnosis(wrongTailnet, listOf("omarchy", "omarchy.taila4f1b9.ts.net")),
        )

        // In the right tailnet, but the computer itself is offline.
        val peerOffline = TailscaleStatus(
            available = true,
            localIp = "100.64.0.1",
            peers = listOf(TailscalePeer("node-id", "omarchy", "omarchy.taila4f1b9.ts.net", "100.107.85.3", false)),
        )
        assertEquals(
            "This computer is offline on the tailnet — it isn't connected to Tailscale right now.",
            tailnetUnreachableDiagnosis(peerOffline, listOf("omarchy")),
        )

        // Peer present and online: no better story than the generic failure.
        val online = peerOffline.copy(peers = listOf(peerOffline.peers.single().copy(online = true)))
        assertNull(tailnetUnreachableDiagnosis(online, listOf("omarchy")))
    }

    @Test
    fun unreachableDiagnosisMatchesPeersKnownOnlyByTheirTailnetIp() {
        // The host was typed/saved as its raw 100.x address and the peer is in
        // this tailnet but offline: must NOT be misreported as "wrong tailnet".
        val peerOffline = TailscaleStatus(
            available = true,
            localIp = "100.64.0.1",
            peers = listOf(TailscalePeer("node-id", "omarchy", "omarchy.taila4f1b9.ts.net", "100.107.85.3", false)),
        )
        assertEquals(
            "This computer is offline on the tailnet — it isn't connected to Tailscale right now.",
            tailnetUnreachableDiagnosis(peerOffline, listOf("100.107.85.3")),
        )
        assertEquals(
            "This computer is offline on the tailnet — it isn't connected to Tailscale right now.",
            tailnetUnreachableDiagnosis(peerOffline, listOf("vnc://100.107.85.3:5900")),
            "schemes and ports are stripped before matching",
        )

        // Same address, peer online: no better story than the generic failure.
        val online = peerOffline.copy(peers = listOf(peerOffline.peers.single().copy(online = true)))
        assertNull(tailnetUnreachableDiagnosis(online, listOf("100.107.85.3")))
    }
}
