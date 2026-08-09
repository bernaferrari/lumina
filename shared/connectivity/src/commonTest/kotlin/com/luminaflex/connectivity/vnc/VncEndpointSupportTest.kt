package com.luminaflex.connectivity.vnc

import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.TransportType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VncEndpointSupportTest {
    @Test
    fun detectsVncHostIdByPort() {
        assertTrue(isVncHostId("192.168.1.10:5900"))
        assertTrue(isVncHostAddress("vnc://mac.local:5900"))
    }

    @Test
    fun buildsVncProfile() {
        val profile = connectionProfileForHost("studio:5900", "Studio Mac")
        assertEquals(TransportType.VNC, profile.preferredTransport)
        assertEquals(5900, profile.vncPort)
    }

    @Test
    fun formatsVncAddress() {
        assertEquals("vnc://host:5900", formatVncHostAddress("host", 5900))
    }

    @Test
    fun bareHostIdIsNotVnc() {
        assertFalse(isVncHostId("office-mac"))
        assertFalse(isVncHostId("123456789"))
    }

    @Test
    fun resolvesVncSessionFromProfile() {
        val profile =
            ConnectionProfile(
                id = "1",
                name = "Mac",
                hostId = "mac",
                preferredTransport = TransportType.VNC,
            )
        assertTrue(isVncSession(profile, "192.168.0.2:5900"))
    }
}
