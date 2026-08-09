package com.luminaflex.domain.config

import com.luminaflex.domain.model.LuminaConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LuminaYamlDefaultsTest {
    @Test
    fun mergeRelayFromQuotedUrl() {
        val yaml =
            """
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

    @Test
    fun mergeStunAndTurnFromConnectivitySection() {
        val yaml =
            """
            connectivity:
              stunUrls:
                - "stun:127.0.0.1:3478"
              turnUrl: "turn:127.0.0.1:3478"
              turnUsername: lumina
              turnCredential: secret
            """.trimIndent()
        val merged = LuminaYamlDefaults.mergeFromYamlText(LuminaConfig(), yaml)
        assertEquals(listOf("stun:127.0.0.1:3478"), merged.connectivity.stunUrls)
        assertEquals("turn:127.0.0.1:3478", merged.connectivity.turnUrl)
        assertEquals("lumina", merged.connectivity.turnUsername)
        assertEquals("secret", merged.connectivity.turnCredential)
    }

    @Test
    fun exportRoundTripRelay() {
        val cfg =
            LuminaConfig().copy(
                connectivity = LuminaConfig().connectivity.copy(relayUrl = "https://relay.test"),
            )
        val yaml = LuminaYamlDefaults.exportMinimalYaml(cfg)
        val back = LuminaYamlDefaults.mergeFromYamlText(LuminaConfig(), yaml)
        assertEquals("https://relay.test", back.connectivity.relayUrl)
    }
}
