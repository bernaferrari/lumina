package com.lumina.domain.connectivity

import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.TransportType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class SessionTransportPolicyTest {
    @Test
    fun clientTransportType_uses_profile_override_when_set() {
        val config = LuminaConfig()
        val profile =
            ConnectionProfile(
                id = "p1",
                name = "Host",
                hostId = "host-1",
                preferredTransportOverride = TransportPreference.WEBRTC,
            )
        assertEquals(
            TransportType.WEBRTC,
            SessionTransportPolicy.clientTransportType(config, profile),
        )
    }

    @Test
    fun relayTransportWireName_is_non_empty() {
        val config = LuminaConfig()
        val profile = ConnectionProfile(id = "p1", name = "Host", hostId = "host-1")
        val wire = SessionTransportPolicy.relayTransportWireName(config, profile)
        assertNotEquals("", wire)
    }
}
