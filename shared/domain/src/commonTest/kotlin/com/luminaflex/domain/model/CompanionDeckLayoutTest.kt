package com.luminaflex.domain.model

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CompanionDeckLayoutTest {
    @Test
    fun layoutPreferenceRoundTripsPerHost() {
        val settings = ViewerSettings()
            .setCompanionDeckLayout("host-a", CompanionDeckLayout.THREE_COLUMNS)
            .setCompanionDeckLayout("host-b", CompanionDeckLayout.ONE_COLUMN)
        val restored = Json.decodeFromString<LuminaConfig>(Json.encodeToString(LuminaConfig(viewer = settings))).viewer

        assertEquals(CompanionDeckLayout.THREE_COLUMNS, restored.companionDeckLayout("host-a"))
        assertEquals(CompanionDeckLayout.ONE_COLUMN, restored.companionDeckLayout("host-b"))
        assertEquals(CompanionDeckLayout.AUTO, restored.companionDeckLayout("host-c"))
        assertEquals(setOf("host-a", "host-b"), restored.companionDeckLayouts.keys)
    }

    @Test
    fun malformedAndBlankLayoutPreferencesFailClosedWithoutCreatingEntries() {
        val malformed = ViewerSettings(companionDeckLayouts = mapOf("host-a" to "future_layout"))
        assertEquals(CompanionDeckLayout.AUTO, malformed.companionDeckLayout("host-a"))

        val unchanged = malformed.setCompanionDeckLayout("", CompanionDeckLayout.TWO_COLUMNS)
        assertTrue(unchanged.companionDeckLayouts == malformed.companionDeckLayouts)
        assertEquals(CompanionDeckLayout.AUTO, unchanged.companionDeckLayout(""))
    }
}
