package com.luminaflex.ui.relay

import com.luminaflex.connectivity.relay.RelayPendingSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RelayHostAuthorizationTest {
    @Test
    fun productionPendingSecretIsPassedWithOnlyThisHostConnection() {
        val pending = Json.decodeFromString<RelayPendingSession>(
            """{"sessionId":"support","sessionToken":"signal-token","relayEndpoint":"ws://example.test","agreedTransport":"WEBRTC","e2eeSecret":"support-secret"}""",
        )
        val envelope = Json.parseToJsonElement(encodeRelayHostAuthorization(pending.sessionToken, pending.e2eeSecret)).jsonObject
        assertEquals("1", envelope.getValue("luminaHostAuth").jsonPrimitive.content)
        assertEquals("signal-token", envelope.getValue("sessionToken").jsonPrimitive.content)
        assertEquals("support-secret", envelope.getValue("credential").jsonPrimitive.content)
        assertEquals("next-token", encodeRelayHostAuthorization("next-token", null))
        val normal = Json.decodeFromString<RelayPendingSession>(
            """{"sessionId":"normal","sessionToken":"next-token","relayEndpoint":"ws://example.test"}""",
        )
        assertNull(normal.e2eeSecret)
    }
}
