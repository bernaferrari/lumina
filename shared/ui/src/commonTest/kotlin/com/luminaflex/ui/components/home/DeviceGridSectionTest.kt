package com.luminaflex.ui.components.home

import kotlin.test.Test
import kotlin.test.assertEquals

class DeviceGridSectionTest {
    @Test
    fun formats_authenticated_last_seen_at_stable_boundaries() {
        val now = 604_800_000L

        assertEquals("just now", formatLastSeenLabel(now - 59_999L, now))
        assertEquals("1m ago", formatLastSeenLabel(now - 60_000L, now))
        assertEquals("1h ago", formatLastSeenLabel(now - 3_600_000L, now))
        assertEquals("1d ago", formatLastSeenLabel(now - 86_400_000L, now))
        assertEquals("1w ago", formatLastSeenLabel(now - 604_800_000L, now))
    }

    @Test
    fun future_verification_time_does_not_render_negative_age() {
        assertEquals("just now", formatLastSeenLabel(10L, nowEpochMs = 0L))
    }
}
