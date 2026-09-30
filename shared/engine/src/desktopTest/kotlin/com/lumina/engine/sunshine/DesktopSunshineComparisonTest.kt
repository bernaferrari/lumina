package com.lumina.engine.sunshine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class DesktopSunshineComparisonTest {
    private val configured = SunshineStreamRequest("saved-host", "paired-identity", "hevc", 1920, 1080, 30, 12_000)

    @Test
    fun comparisonUsesPhoneDefaultWorkloadAndPreservesConnectionIdentity() {
        val effective = desktopSunshineComparisonRequest(configured, "moonlight-default")
        assertEquals(listOf(1280, 720, 60, 10_000), listOf(effective.width, effective.height, effective.fps, effective.bitrateKbps))
        assertEquals(configured.host, effective.host)
        assertEquals(configured.identityJson, effective.identityJson)
        assertEquals(configured.codec, effective.codec)
    }

    @Test
    fun normalDesktopRunPreservesConfiguredRequest() {
        assertSame(configured, desktopSunshineComparisonRequest(configured, null))
        assertSame(configured, desktopSunshineComparisonRequest(configured, ""))
    }

    @Test
    fun misspelledProfileCannotSilentlyRunAnUnmatchedComparison() {
        assertFailsWith<IllegalStateException> { desktopSunshineComparisonRequest(configured, "moonlight") }
    }
}
