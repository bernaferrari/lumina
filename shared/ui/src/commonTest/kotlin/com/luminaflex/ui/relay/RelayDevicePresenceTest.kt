package com.luminaflex.ui.relay

import com.luminaflex.domain.model.HostOnlineStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RelayDevicePresenceTest {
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
