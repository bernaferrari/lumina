package com.luminaflex.connectivity.relay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The relay now requires a device token on GET /v1/bootstrap and GET /v1/devices.
 * [relayAuthedUrl] is what both [RelayBootstrapClient.fetch] and
 * [KtorRelayDeviceRegistry.listDevices] use to build those request URLs, so this
 * asserts the device auth query params land on the wire when a token is present.
 */
class RelayAuthUrlTest {
    @Test
    fun appendsDeviceIdAndTokenToBootstrapRequest() {
        val url = relayAuthedUrl("https://relay.example.com/", "/v1/bootstrap", "123456789", "tok-abc")
        assertTrue(url.startsWith("https://relay.example.com/v1/bootstrap?"))
        assertTrue("expected deviceId query param in $url") { url.contains("deviceId=123456789") }
        assertTrue("expected token query param in $url") { url.contains("token=tok-abc") }
    }

    @Test
    fun appendsDeviceIdAndTokenToDevicesRequest() {
        val url = relayAuthedUrl("https://relay.example.com", "/v1/devices", "987654321", "secret")
        assertTrue(url.contains("/v1/devices?"))
        assertTrue(url.contains("deviceId=987654321"))
        assertTrue(url.contains("token=secret"))
    }

    @Test
    fun omitsAuthWhenNoTokenSoFirstRunStaysAnonymous() {
        val url = relayAuthedUrl("https://relay.example.com", "/v1/devices", null, null)
        assertEquals("https://relay.example.com/v1/devices", url)
        assertFalse(url.contains("token"))
    }

    @Test
    fun omitsAuthWhenOnlyOneCredentialPresent() {
        // Partial creds must not produce a half-authed request.
        val url = relayAuthedUrl("https://relay.example.com", "/v1/bootstrap", "123456789", "   ")
        assertEquals("https://relay.example.com/v1/bootstrap", url)
    }
}
