package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.Capability
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.TransportType
import com.lumina.engine.rust.FfiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SessionRelayFallbackTest {
    private val profile = ConnectionProfile(
        "saved",
        "Computer",
        hostId = "paired",
        relayUrl = "https://relay.test",
        relayDeviceId = "123456789",
        relayRoutingPassword = "fixture-routing-authorization",
    )
    private val base = LuminaConfig()
    private val config = base.copy(
        app = base.app.copy(autoReconnectSessions = false),
        connectivity = base.connectivity.copy(tailscaleEnabled = false, relayFallback = true),
        security = base.security.copy(pairingCertificates = mapOf("paired" to "pinned-der")),
    )
    private val capability = Capability(transport = TransportType.QUIC)
    private val session = NegotiatedSession(
        "attempt",
        SessionRole.VIEWER,
        capability,
        capability,
        capability,
        hostAddress = "192.0.2.1:4434",
        hostCertB64 = "pinned-der",
        e2eeCredential = "fixture-credential",
    )
    private val offline = FfiException("connection failed", code = "ConnectionFailed")

    @Test
    fun fallbackKeepsIdentityAndRoutingFieldsButCannotLoop() {
        val fallback = assertNotNull(relayFallbackProfile(profile, config, session, offline, videoEnabled = true))
        assertEquals(profile.copy(directP2P = false), fallback)
        assertNull(relayFallbackProfile(fallback, config, session, offline, videoEnabled = true))
    }

    @Test
    fun explicitRoutesAndVideoOffNeverSilentlyChange() {
        assertNull(relayFallbackProfile(profile.copy(tailscaleEnabled = true), config, session, offline, true))
        assertNull(
            relayFallbackProfile(
                profile,
                config.copy(connectivity = config.connectivity.copy(tailscaleEnabled = true, preferTailscaleOverLan = true)),
                session,
                offline,
                true,
            ),
        )
        assertNull(
            relayFallbackProfile(
                profile,
                config.copy(connectivity = config.connectivity.copy(relayFallback = false)),
                session,
                offline,
                true,
            ),
        )
        assertNull(relayFallbackProfile(profile, config, session, offline, false))
    }

    @Test
    fun unpairedOrChangedIdentityAndTrustFailuresNeverFallback() {
        assertNull(relayFallbackProfile(profile, config, session.copy(hostCertB64 = "different"), offline, true))
        assertNull(relayFallbackProfile(profile, config, session.copy(e2eeCredential = null), offline, true))
        assertNull(relayFallbackProfile(profile.copy(relayDeviceId = null), config, session, offline, true))
        assertNull(relayFallbackProfile(profile.copy(relayRoutingPassword = null), config, session, offline, true))
        assertNull(relayFallbackProfile(profile, config, session, FfiException("TLS rejected", code = "AuthFailed"), true))
        assertNull(relayFallbackProfile(profile, config, session, IllegalArgumentException("network configuration invalid"), true))
    }

    @Test
    fun alreadyRelayedSessionNeverFallsBackAgain() {
        assertNull(
            relayFallbackProfile(profile, config, session.copy(agreed = capability.copy(transport = TransportType.WEBRTC)), offline, true),
        )
    }
}
