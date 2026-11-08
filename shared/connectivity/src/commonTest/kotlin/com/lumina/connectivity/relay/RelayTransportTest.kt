package com.lumina.connectivity.relay

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Relay `agreedTransport` on connect/pending is covered end-to-end in
 * `lumina-relay` (`connect_device_with_transport_moq_pending_returns_agreed`).
 * commonTest has no Ktor MockEngine dependency, so we assert the client DTO
 * deserializes the relay JSON contract here.
 */
class RelayTransportTest {
    @Test
    fun relayRetryPolicySeparatesNetworkAndServerOutagesFromPermanentDenials() {
        assertTrue(RelayConnectivityException("Relay timed out").retryable)
        for (status in listOf(408, 429, 500, 502, 503, 504)) {
            assertTrue(RelayServerException("Relay failure", statusCode = status).retryable)
        }
        for (status in listOf(400, 401, 403, 404, 409)) {
            assertFalse(RelayServerException("Relay failure", statusCode = status).retryable)
        }
        assertFalse(RelayAuthException("Connection timed out while credentials were rejected").retryable)
    }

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
