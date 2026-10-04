package com.lumina.ui.relay

import com.lumina.ui.platform.buildEmbeddedHostInvitation
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Clock

class RelayHostAuthorizationTest {
    private fun nativeInvite(permissions: String = "[\"view\"]", credential: String = "owner-only-endpoint-key-32-characters") =
        """{"deviceId":"owner-invitation","credential":"$credential","certificate":"${"M".repeat(
            128,
        )}","permissions":$permissions,"expiresAtEpochMs":${Clock.System.now().toEpochMilliseconds() + 300_000}}"""

    @Test
    fun invitationCopiesOnlyOwnerAuthorityAndIndependentRouting() {
        val link =
            buildEmbeddedHostInvitation(
                nativeInvite(),
                "Shared phone",
                null,
                "123456789",
                "https://relay.example.test",
                "relay-routing-password",
            )
        val data = link.substringAfter("data=")
        val payload = Json.parseToJsonElement(
            Base64.UrlSafe.decode(data.padEnd((data.length + 3) / 4 * 4, '=')).decodeToString(),
        ).jsonObject
        assertEquals("owner-invitation", payload.getValue("deviceId").jsonPrimitive.content)
        assertEquals("123456789", payload.getValue("relayDeviceId").jsonPrimitive.content)
        assertEquals("owner-only-endpoint-key-32-characters", payload.getValue("credential").jsonPrimitive.content)
        assertEquals("relay-routing-password", payload.getValue("relayRoutingPassword").jsonPrimitive.content)
        assertFalse(payload.containsKey("address"), "A relay invitation must not invent a direct address")
        assertFalse(payload.containsKey("grantId"), "Private native authority handles never leave the owner")
    }

    @Test
    fun unsupportedScopesMissingRouteAndRoutingKeyReuseFailClosed() {
        assertFailsWith<IllegalArgumentException> {
            buildEmbeddedHostInvitation(nativeInvite("[\"input\"]"), "Phone", null, "123456789", null, null)
        }
        assertFailsWith<IllegalArgumentException> {
            buildEmbeddedHostInvitation(nativeInvite("[\"administration\"]"), "Phone", null, "123456789", null, null)
        }
        assertFailsWith<IllegalArgumentException> { buildEmbeddedHostInvitation(nativeInvite(), "Phone", null, null, null, null) }
        assertFailsWith<IllegalArgumentException> {
            buildEmbeddedHostInvitation(
                nativeInvite(credential = "relay-password-that-is-long-enough"),
                "Phone",
                null,
                "123456789",
                null,
                "relay-password-that-is-long-enough",
            )
        }
    }
}
