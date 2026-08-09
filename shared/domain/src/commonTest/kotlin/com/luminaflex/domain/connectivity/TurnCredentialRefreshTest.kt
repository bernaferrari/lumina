package com.luminaflex.domain.connectivity

import com.luminaflex.domain.model.IceServerConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TurnCredentialRefreshTest {
    @Test
    fun earliestExpiry_picksMinimumRestUsername() {
        val servers =
            listOf(
                IceServerConfig(urls = listOf("stun:x")),
                IceServerConfig(
                    urls = listOf("turn:x"),
                    username = "1700003600:sess-a",
                    credential = "a",
                ),
                IceServerConfig(
                    urls = listOf("turn:y"),
                    username = "1700001000:sess-b",
                    credential = "b",
                ),
            )
        assertEquals(1_700_001_000L, TurnCredentialRefresh.earliestExpiryEpochSec(servers))
    }

    @Test
    fun earliestExpiry_nullWhenNoRestUsernames() {
        assertNull(
            TurnCredentialRefresh.earliestExpiryEpochSec(
                listOf(IceServerConfig(urls = listOf("stun:x"), username = "lumina")),
            ),
        )
    }

    @Test
    fun delayMs_refreshesFiveMinutesEarly() {
        val expiry = 1_700_003_600L
        val now = expiry - 3_600L // one hour before expiry
        // refreshAt = expiry - 300 = now + 3300 → 3300s
        assertEquals(3_300_000L, TurnCredentialRefresh.delayMsUntilRefresh(expiry, now))
    }

    @Test
    fun delayMs_clampsToMinimumThirtySeconds() {
        val now = 1_000L
        val expiry = now + 10L // already past lead window
        assertEquals(30_000L, TurnCredentialRefresh.delayMsUntilRefresh(expiry, now))
    }
}
