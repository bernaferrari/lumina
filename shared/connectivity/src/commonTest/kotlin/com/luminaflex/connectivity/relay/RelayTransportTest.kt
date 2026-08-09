package com.luminaflex.connectivity.relay

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Relay `agreedTransport` on connect/pending is covered end-to-end in
 * `lumina-relay` (`connect_device_with_transport_moq_pending_returns_agreed`).
 * commonTest has no Ktor MockEngine dependency, so we assert the client DTO
 * deserializes the relay JSON contract here.
 */
class RelayTransportTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun connectResponseDeserializesAgreedTransportMoq() {
        val payload =
            """
            {
              "sessionId": "sess-moq",
              "token": "tok-moq",
              "relayEndpoint": "http://relay.test:8080",
              "agreedTransport": "MOQ"
            }
            """.trimIndent()
        val connection = json.decodeFromString<RelayDeviceConnection>(payload)
        assertEquals("MOQ", connection.agreedTransport)
    }

    @Test
    fun pendingSessionDeserializesAgreedTransportMoq() {
        val payload =
            """
            {
              "sessionId": "sess-moq",
              "sessionToken": "tok-moq",
              "relayEndpoint": "http://relay.test:8080",
              "agreedTransport": "MOQ"
            }
            """.trimIndent()
        val pending = json.decodeFromString<RelayPendingSession>(payload)
        assertEquals("MOQ", pending.agreedTransport)
    }
}
