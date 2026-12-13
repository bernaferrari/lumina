package com.lumina.connectivity.tailscale

import kotlinx.coroutines.runBlocking
import java.net.SocketException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AndroidTailscaleProbeTest {
    @Test
    fun explicitPeersDoNotRequireAVpnInterfaceSnapshot() = runBlocking {
        val probe = TailscaleProbe()
        for (peer in listOf("studio.example.ts.net", "100.66.0.9", "fd7a:115c:a1e0::9")) {
            assertEquals(peer, probe.resolvePeer(peer))
        }
    }

    @Test
    fun ordinaryLanNamesAndAddressesAreNotTailnetPeers() = runBlocking {
        val probe = TailscaleProbe()
        for (peer in listOf("studio.local", "192.168.1.9", "studio.example.ts.net.local", "studio")) {
            assertNull(probe.resolvePeer(peer))
        }
    }

    @Test
    fun unavailableInterfaceSnapshotsLeaveStatusUnknown() {
        val unknown = TailscaleStatus(available = false)
        assertEquals(unknown, androidTailscaleStatus { null })
        assertEquals(unknown, androidTailscaleStatus { throw SecurityException() })
        assertEquals(unknown, androidTailscaleStatus { sequence { throw SocketException() } })
    }

    @Test
    fun prefersIpv4AcrossInterfacesAndKeepsIpv6WhenItIsTheOnlyOption() {
        val ipv6 = ActiveInterface("tun0", listOf("fd7a:115c:a1e0::9%tun0"))
        val ipv4 = ActiveInterface("tun1", listOf("192.168.1.9", "100.66.0.9"))
        assertEquals("100.66.0.9", androidTailscaleStatus { sequenceOf(ipv6, ipv4) }.localIp)
        assertEquals("fd7a:115c:a1e0::9", androidTailscaleStatus { sequenceOf(ipv6) }.localIp)
    }
}
