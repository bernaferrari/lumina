package com.lumina.domain.config

import com.lumina.domain.model.LuminaConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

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

    @Test
    fun exportedNullTurnCredentialDoesNotRoundTripAsLiteralString() {
        val cfg =
            LuminaConfig().copy(
                connectivity =
                LuminaConfig().connectivity.copy(
                    turnUrl = "turn:turn.test:3478",
                    turnUsername = "lumina",
                ),
            )

        val back = LuminaYamlDefaults.mergeFromYamlText(LuminaConfig(), LuminaYamlDefaults.exportMinimalYaml(cfg))
        assertNull(back.connectivity.turnCredential)
    }

    @Test
    fun exportNeverLeaksTheTurnCredentialPlaintext() {
        val config =
            LuminaConfig().copy(
                connectivity =
                LuminaConfig().connectivity.copy(
                    relayUrl = "https://relay.test",
                    turnUrl = "turn:turn.test:3478",
                    turnUsername = "lumina",
                    turnCredential = "super-secret-cred",
                ),
            )

        val exported = LuminaYamlDefaults.exportMinimalYaml(config)

        assertFalse(exported.contains("super-secret-cred"))
        assertTrue(exported.contains("turnCredential: null"))
    }

    @Test
    fun mergeReplacesCompiledDefaultStunUrlsWithBundledOnes() {
        val yaml =
            """
            connectivity:
              stunUrls:
                - "stun:custom.test:3478"
            """.trimIndent()
        val merged = LuminaYamlDefaults.mergeFromYamlText(LuminaConfig(), yaml)
        assertEquals(listOf("stun:custom.test:3478"), merged.connectivity.stunUrls)
    }

    @Test
    fun mergeKeepsUserEditedStunUrls() {
        val base =
            LuminaConfig().copy(
                connectivity = LuminaConfig().connectivity.copy(stunUrls = listOf("stun:mine.test:3478")),
            )
        val yaml =
            """
            connectivity:
              stunUrls:
                - "stun:bundled.test:3478"
            """.trimIndent()
        val merged = LuminaYamlDefaults.mergeFromYamlText(base, yaml)
        assertEquals(listOf("stun:mine.test:3478"), merged.connectivity.stunUrls)
    }
}
