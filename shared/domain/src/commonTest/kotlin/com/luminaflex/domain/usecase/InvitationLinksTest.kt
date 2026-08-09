package com.luminaflex.domain.usecase

import com.luminaflex.domain.model.SessionInvitation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class InvitationLinksTest {
    private val full =
        SessionInvitation(
            deviceId = "123456789",
            password = "p@ss word",
            relayUrl = "https://relay.example.com",
            supportCode = "ABC123",
        )

    @Test
    fun buildDeepLinkEmitsAllPresentFields() {
        val link = InvitationLinks.buildDeepLink(full)
        assertNotNull(link)
        assertEquals(true, link.startsWith("lumina://connect?"))
        // device id appears verbatim (digits only, no encoding)
        assertEquals(true, link.contains("deviceId=123456789"))
        // password with space/special char must be percent-encoded
        assertEquals(true, link.contains("password=p%40ss%20word"))
        // relay url value is fully encoded
        assertEquals(true, link.contains("relay=https%3A%2F%2Frelay.example.com"))
        assertEquals(true, link.contains("code=ABC123"))
    }

    @Test
    fun buildDeepLinkOmitsBlankOptionals() {
        val link =
            InvitationLinks.buildDeepLink(
                SessionInvitation(deviceId = "987654321"),
            )
        assertEquals("lumina://connect?deviceId=987654321", link)
    }

    @Test
    fun buildDeepLinkRejectsMissingDeviceId() {
        assertNull(InvitationLinks.buildDeepLink(SessionInvitation(deviceId = "")))
        assertNull(InvitationLinks.buildDeepLink(SessionInvitation(deviceId = "   ")))
    }

    @Test
    fun buildWebUrlUsesRelayHostWithFragment() {
        val url = InvitationLinks.buildWebUrl(full)
        assertEquals(
            "https://relay.example.com/#deviceId=123456789&password=p%40ss%20word&code=ABC123",
            url,
        )
    }

    @Test
    fun buildWebUrlNeedsRelayHost() {
        assertNull(InvitationLinks.buildWebUrl(full.copy(relayUrl = null)))
    }

    @Test
    fun parseRoundTripsAppDeepLink() {
        val link = InvitationLinks.buildDeepLink(full)!!
        val parsed = InvitationLinks.parse(link)
        assertEquals(full, parsed)
    }

    @Test
    fun parseRoundTripsWebUrl() {
        val url = InvitationLinks.buildWebUrl(full)!!
        val parsed = InvitationLinks.parse(url)
        // web URLs embed relay via the host (not a param), so round-trip still carries it
        assertEquals(full, parsed)
    }

    @Test
    fun parseAcceptsLowercaseScheme() {
        val parsed = InvitationLinks.parse("LUMINA://connect?deviceId=111222333&password=secret")
        assertEquals(
            SessionInvitation(deviceId = "111222333", password = "secret"),
            parsed,
        )
    }

    @Test
    fun parseHttpFragmentWithoutDeviceIdIsRejected() {
        assertNull(InvitationLinks.parse("https://relay.example.com/#password=secret"))
    }

    @Test
    fun parseRejectsUnrelatedStrings() {
        assertNull(InvitationLinks.parse(""))
        assertNull(InvitationLinks.parse("not a link"))
        assertNull(InvitationLinks.parse("vnc://10.0.0.1:5900"))
        assertNull(InvitationLinks.parse("lumina://connect")) // no query
    }

    @Test
    fun parseDecodesPlusAsSpace() {
        val parsed = InvitationLinks.parse("lumina://connect?deviceId=999&password=ab+c")
        assertEquals(SessionInvitation(deviceId = "999", password = "ab c"), parsed)
    }
}
