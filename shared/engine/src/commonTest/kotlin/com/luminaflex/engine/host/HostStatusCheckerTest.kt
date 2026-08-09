package com.luminaflex.engine.host

import com.luminaflex.domain.model.HostOnlineStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers the relay JSON contract, the absent→offline mapping, and the cache
 * freshness rule that [HostStatusChecker] is built on. Kept free of any HTTP /
 * coroutine-test dependency to match the engine module's `commonTest` setup
 * (which only ships `kotlin-test`).
 */
class HostStatusCheckerTest {
    @Test
    fun parse_maps_online_devices_and_converts_last_seen_to_millis() {
        val json = """{"devices":[
            {"id":"111111111","online":true,"lastSeen":100.5},
            {"id":"222222222","online":true,"lastSeen":90.0,"pinned":true}
        ]}"""
        val map = parseRelayDevices(json)

        val first = map.getValue("111111111")
        assertTrue(first.online)
        assertEquals(100_500L, first.lastSeenEpochMs)

        val second = map.getValue("222222222")
        assertTrue(second.online)
        assertEquals(90_000L, second.lastSeenEpochMs)
    }

    @Test
    fun parse_ignores_unknown_fields_and_defaults_missing_values() {
        // `pinned` is unknown to the DTO; `online`/`lastSeen` are omitted.
        val map = parseRelayDevices("""{"devices":[{"id":"333333333","pinned":true}]}""")
        val only = map.getValue("333333333")
        assertFalse(only.online)
        assertNull(only.lastSeenEpochMs)
    }

    @Test
    fun parse_zero_last_seen_is_treated_as_unknown() {
        val map =
            parseRelayDevices(
                """{"devices":[{"id":"111111111","online":true,"lastSeen":0}]}""",
            )
        assertNull(map.getValue("111111111").lastSeenEpochMs)
    }

    @Test
    fun parse_empty_device_list() {
        assertTrue(parseRelayDevices("""{"devices":[]}""").isEmpty())
    }

    @Test
    fun resolve_reports_absent_hosts_as_offline() {
        val deviceMap =
            mapOf(
                "111111111" to HostOnlineStatus("111111111", online = true, lastSeenEpochMs = 1L),
            )
        val result = resolveStatuses(deviceMap, listOf("111111111", "999999999"))

        assertTrue(result.getValue("111111111").online)
        val absent = result.getValue("999999999")
        assertFalse(absent.online)
        assertNull(absent.lastSeenEpochMs)
    }

    @Test
    fun resolve_preserves_request_order() {
        val deviceMap =
            mapOf(
                "111111111" to HostOnlineStatus("111111111", online = true, lastSeenEpochMs = null),
            )
        val result = resolveStatuses(deviceMap, listOf("999999999", "111111111"))
        assertEquals(listOf("999999999", "111111111"), result.keys.toList())
    }

    @Test
    fun cache_is_fresh_strictly_within_ttl_then_stale() {
        assertTrue(isCacheFresh(fetchedAt = 100_000L, now = 109_999L, ttlMs = 10_000L), "within TTL")
        assertFalse(isCacheFresh(fetchedAt = 100_000L, now = 110_000L, ttlMs = 10_000L), "at TTL boundary")
        assertFalse(isCacheFresh(fetchedAt = 100_000L, now = 200_000L, ttlMs = 10_000L), "past TTL")
    }
}
