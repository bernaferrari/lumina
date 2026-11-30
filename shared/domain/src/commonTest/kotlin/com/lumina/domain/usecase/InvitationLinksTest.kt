package com.lumina.domain.usecase

import com.lumina.domain.model.SessionInvitation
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
    fun buildDeepLinkOmitsPassword() {
        val link = InvitationLinks.buildDeepLink(full)
        assertNotNull(link)
        assertEquals(true, link.startsWith("lumina://connect?"))
        // device id appears verbatim (digits only, no encoding)
        assertEquals(true, link.contains("deviceId=123456789"))
        // the long-lived device password must never be embedded in a shareable link
        assertEquals(false, link.contains("password"))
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
            "https://relay.example.com/#deviceId=123456789&code=ABC123",
            url,
        )
        // the password must never appear in the scannable web URL fragment either
        assertEquals(false, url!!.contains("password"))
    }

    @Test
    fun buildWebUrlNeedsRelayHost() {
        assertNull(InvitationLinks.buildWebUrl(full.copy(relayUrl = null)))
    }

    @Test
    fun parseRoundTripsAppDeepLink() {
        val link = InvitationLinks.buildDeepLink(full)!!
        val parsed = InvitationLinks.parse(link)
        // password is deliberately dropped from links, everything else round-trips
        assertEquals(full.copy(password = null), parsed)
    }

    @Test
    fun parseRoundTripsWebUrl() {
        val url = InvitationLinks.buildWebUrl(full)!!
        val parsed = InvitationLinks.parse(url)
        // web URLs embed relay via the host (not a param), so round-trip still carries it
        assertEquals(full.copy(password = null), parsed)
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

    @Test
    fun parseStillAcceptsLegacyLinksWithPassword() {
        // Links generated before password removal keep working on old app versions.
        val parsed =
            InvitationLinks.parse("lumina://connect?deviceId=111222333&password=legacy")
        assertEquals(
            SessionInvitation(deviceId = "111222333", password = "legacy"),
            parsed,
        )
    }

    @Test
    fun parseRejectsAppLinkWithSuffixAuthority() {
        assertNull(InvitationLinks.parse("lumina://connect.evil.com?deviceId=123456789"))
    }

    @Test
    fun parseRejectsNonHttpRelayParameter() {
        assertNull(
            InvitationLinks.parse("lumina://connect?deviceId=123456789&relay=javascript:alert(1)"),
        )
        assertNull(
            InvitationLinks.parse("lumina://connect?deviceId=123456789&relay=file:///etc/passwd"),
        )
    }

    @Test
    fun parseAppLinkIgnoresTrailingFragment() {
        val parsed = InvitationLinks.parse("lumina://connect?deviceId=123456789&code=654321#trailing")
        assertEquals("654321", parsed?.supportCode)
    }

    @Test
    fun parsePreservesLiteralUtf8QueryCharacters() {
        val parsed = InvitationLinks.parse("lumina://connect?deviceId=123456789&password=hé😀")
        assertEquals("hé😀", parsed?.password)
    }
}
