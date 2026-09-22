package com.luminaflex.connectivity.vnc

import com.luminaflex.connectivity.rdp.resolveRdpPort
import com.luminaflex.connectivity.rdp.toRdpMachine
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.VncMachine
import kotlin.test.Test
import kotlin.test.assertEquals

class ProtocolEndpointRoundTripTest {
    @Test
    fun directVncAddressKeepsExplicitPort() {
        assertEquals(5901, connectionProfileForHost("studio:5901").vncPort)
        assertEquals(15900, connectionProfileForHost("vnc://studio:15900").vncPort)
    }

    @Test
    fun savedVncCustomPortSurvivesLoading() {
        val machine = VncMachine("vnc", "Studio", "studio", port = 15900)
        assertEquals(machine, machine.toConnectionProfile().toVncMachine())
    }

    @Test
    fun savedIpv6MachinesRoundTripWithoutTreatingPortAsAddress() {
        val vnc = VncMachine("vnc", "Studio", "fd7a:115c:a1e0::1", port = 5901)
        val rdp = RdpMachine("rdp", "Work", "fd7a:115c:a1e0::2", port = 13389, username = "user")
        assertEquals("vnc://[fd7a:115c:a1e0::1]:5901", vnc.hostEndpointId())
        assertEquals(vnc, vnc.toConnectionProfile().toVncMachine())
        assertEquals("rdp://[fd7a:115c:a1e0::2]:13389", rdp.hostEndpointId())
        assertEquals(rdp, rdp.toConnectionProfile().toRdpMachine())
    }

    @Test
    fun explicitRdpSchemeKeepsCustomPort() {
        val profile = connectionProfileForHost("rdp://work:13389")
        assertEquals(13389, resolveRdpPort(profile, profile.hostId))
    }
}
