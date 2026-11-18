package com.lumina.ui.relay

import com.lumina.connectivity.relay.manualRelayHostId
import com.lumina.domain.model.HostOnlineStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.ui.viewmodel.home.HomeConnectValidation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RelayDevicePresenceTest {
    @Test
    fun ownership_is_retired_when_an_issuer_is_cleared_and_then_selected_again() {
        val config = HomeConnectValidation.withRelayUrl(LuminaConfig(), "https://relay.example")
        val owner = RelayRegistrationOwner(config.connectivity)
        val cleared = HomeConnectValidation.withoutRelay(config)
        assertTrue(owner.ownsRegistration(config.connectivity))
        assertFalse(owner.ownsRegistration(cleared.connectivity))
        val restored = HomeConnectValidation.withRelayUrl(cleared, "https://relay.example")
        assertFalse(owner.ownsRegistration(restored.connectivity))
    }

    @Test
    fun inventory_addition_and_removal_only_polls_computers_at_the_current_issuer() {
        val config = HomeConnectValidation.withRelayUrl(LuminaConfig(), "https://a.example")
        val current = requireNotNull(manualRelayHostId("https://a.example:443", "123456789"))
        val elsewhere = requireNotNull(manualRelayHostId("https://b.example", "123456789"))
        assertEquals(emptyMap(), relayStatusRoutes(config, setOf(elsewhere)))
        assertEquals(mapOf(current to "123456789"), relayStatusRoutes(config, setOf(current, elsewhere)))
        assertEquals(emptyMap(), relayStatusRoutes(config, emptySet()))
    }

    @Test
    fun successful_probe_preserves_typed_metadata_and_legacy_online_projection() {
        val status = HostOnlineStatus(
            hostId = "relay-host",
            online = true,
            lastSeenEpochMs = 123_000L,
        )

        val snapshot = relayPresenceSnapshot(Result.success(mapOf(status.hostId to status)))

        assertEquals(status, snapshot.reachability["relay-host"])
        assertEquals(true, snapshot.legacyOnline["relay-host"])
    }

    @Test
    fun explicit_offline_is_not_collapsed_into_unknown() {
        val status = HostOnlineStatus(hostId = "relay-host", online = false, lastSeenEpochMs = 120_000L)

        val snapshot = relayPresenceSnapshot(Result.success(mapOf(status.hostId to status)))

        assertEquals(status, snapshot.reachability["relay-host"])
        assertEquals(false, snapshot.legacyOnline["relay-host"])
    }

    @Test
    fun failed_probe_clears_previous_online_projection_to_unknown() {
        val snapshot = relayPresenceSnapshot(Result.failure(IllegalStateException("relay unavailable")))

        assertTrue(snapshot.reachability.isEmpty())
        assertTrue(snapshot.legacyOnline.isEmpty())
    }
}
