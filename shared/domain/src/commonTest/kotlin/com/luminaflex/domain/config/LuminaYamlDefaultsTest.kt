package com.luminaflex.domain.config

import com.luminaflex.domain.model.LuminaConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LuminaYamlDefaultsTest {
    @Test
    fun mergeRelayFromQuotedUrl() {
        val yaml = """
            connectivity:
              relayUrl: https://relay.test.example
        """.trimIndent()
        val merged = LuminaYamlDefaults.mergeRelayFromYamlText(LuminaConfig(), yaml)
        assertEquals("https://relay.test.example", merged.connectivity.relayUrl)
    }

    @Test
    fun mergeIgnoresNullRelay() {
        val yaml = "connectivity:\n  relayUrl: null\n"
        val merged = LuminaYamlDefaults.mergeRelayFromYamlText(LuminaConfig(), yaml)
        assertNull(merged.connectivity.relayUrl)
    }
}