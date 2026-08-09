package com.luminaflex.connectivity.relay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The relay now requires a device token on GET /v1/bootstrap and GET /v1/devices.
 * Bearer credentials must stay in headers so access logs and browser history
 * never retain them.
 */
class RelayAuthUrlTest {
    @Test
    fun keepsBootstrapTokenOutOfUrl() {
        val auth = relayGetAuth("https://relay.example.com/", "/v1/bootstrap", "123456789", "tok-abc")
        assertTrue(auth.url.startsWith("https://relay.example.com/v1/bootstrap?"))
        assertTrue(auth.url.contains("deviceId=123456789"))
        assertFalse(auth.url.contains("tok-abc"))
        assertEquals("Bearer tok-abc", auth.authorization)
    }

    @Test
    fun usesAuthorizationHeaderForDevicesRequest() {
        val auth = relayGetAuth("https://relay.example.com", "/v1/devices", "987654321", "secret")
        assertTrue(auth.url.contains("/v1/devices?"))
        assertTrue(auth.url.contains("deviceId=987654321"))
        assertFalse(auth.url.contains("secret"))
        assertEquals("Bearer secret", auth.authorization)
    }

    @Test
    fun omitsAuthWhenNoTokenSoFirstRunStaysAnonymous() {
        val auth = relayGetAuth("https://relay.example.com", "/v1/devices", null, null)
        assertEquals("https://relay.example.com/v1/devices", auth.url)
        assertEquals(null, auth.authorization)
    }

    @Test
    fun omitsAuthWhenOnlyOneCredentialPresent() {
        // Partial creds must not produce a half-authed request.
        val auth = relayGetAuth("https://relay.example.com", "/v1/bootstrap", "123456789", "   ")
        assertEquals("https://relay.example.com/v1/bootstrap", auth.url)
        assertEquals(null, auth.authorization)
    }
}
