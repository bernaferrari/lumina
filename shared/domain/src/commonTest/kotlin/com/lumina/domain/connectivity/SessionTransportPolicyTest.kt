package com.lumina.domain.connectivity

import com.lumina.domain.model.AppSettings
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.FeatureFlags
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

    @Test
    fun stored_moq_choice_is_ignored_outside_developer_mode() {
        val config = LuminaConfig(app = AppSettings(transportPreference = TransportPreference.MOQ))
        val profile = ConnectionProfile(id = "p1", name = "Host", hostId = "host-1")
        assertEquals(TransportPreference.AUTO, SessionTransportPolicy.effectivePreference(config, profile))
        assertEquals(TransportType.QUIC, SessionTransportPolicy.clientTransportType(config, profile))
        assertEquals(TransportType.WEBRTC, SessionTransportPolicy.relayTransportType(config, profile))
        val pinned = profile.copy(preferredTransportOverride = TransportPreference.MOQ)
        assertEquals(TransportPreference.AUTO, SessionTransportPolicy.effectivePreference(config, pinned))
    }

    @Test
    fun moq_choice_is_honoured_in_developer_mode() {
        val config = LuminaConfig(
            app = AppSettings(transportPreference = TransportPreference.MOQ),
            features = FeatureFlags(developerMode = true),
        )
        val profile = ConnectionProfile(id = "p1", name = "Host", hostId = "host-1")
        assertEquals(TransportType.MOQ, SessionTransportPolicy.clientTransportType(config, profile))
    }
}
