package com.lumina.connectivity.pairing

import com.lumina.domain.model.DeviceTrustPermission
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

internal const val BROWSER_INVITATION_TEST_KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
internal const val BROWSER_INVITATION_TEST_LINK =
    "https://viewer.example.test/screen/#code=123456&device=123456789&key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D" +
        "&relay=https%3A%2F%2Frelay.example.test"

@OptIn(ExperimentalEncodingApi::class)
class BrowserScreenInvitationTest {
    @Test
    fun importsTheBrowserOwnerFragmentWithoutInventingACertificate() {
        val parsed = PairingImportParser.parse(BROWSER_INVITATION_TEST_LINK).getOrThrow()
        assertNull(parsed.certificateDer)
        assertFalse(parsed.directP2P)
        assertEquals(setOf(DeviceTrustPermission.VIEW), parsed.permissions)
        assertEquals(BROWSER_INVITATION_TEST_KEY, parsed.credential)
        assertEquals("https://viewer.example.test", parsed.browserScreen?.applicationOrigin)
        assertEquals("https://relay.example.test", parsed.browserScreen?.relayOrigin)
        assertEquals("123456", parsed.browserScreen?.supportCode)
        assertNull(parsed.relayRoutingPassword)
        assertFalse(parsed.toString().contains(BROWSER_INVITATION_TEST_KEY))
    }

    @Test
    fun duplicateMalformedOrUntrustedInvitationFieldsFailWithSafeFeedback() {
        val invalid = listOf(
            "$BROWSER_INVITATION_TEST_LINK&key=another",
            "$BROWSER_INVITATION_TEST_LINK&device=987654321",
            "$BROWSER_INVITATION_TEST_LINK&relay=https%3A%2F%2Fother.example",
            "$BROWSER_INVITATION_TEST_LINK&expires=1",
            BROWSER_INVITATION_TEST_LINK.replace("code=123456", "code=12345"),
            BROWSER_INVITATION_TEST_LINK.replace("device=123456789", "device=12345678x"),
            BROWSER_INVITATION_TEST_LINK.replace("%3D", "%zz"),
            BROWSER_INVITATION_TEST_LINK.replace("https://viewer", "http://viewer"),
            BROWSER_INVITATION_TEST_LINK.replace("https://viewer", "https://user:pass@viewer"),
            BROWSER_INVITATION_TEST_LINK.replace("/screen/#", "/screen/?key=private#"),
            BROWSER_INVITATION_TEST_LINK.replace("https%3A%2F%2Frelay.example.test", "http%3A%2F%2Frelay.example.test"),
            BROWSER_INVITATION_TEST_LINK.replace("https%3A%2F%2Frelay.example.test", "https%3A%2F%2Frelay.example.test%2Fwrong"),
        )
        invalid.forEach { link ->
            val result = PairingImportParser.parse(link)
            assertTrue(result.isFailure)
            assertFalse(result.exceptionOrNull().toString().contains(BROWSER_INVITATION_TEST_KEY))
        }
    }

    @Test
    fun rotatedKeyAndChangedOriginAreDifferentAuthorities() {
        val original = PairingImportParser.parse(BROWSER_INVITATION_TEST_LINK).getOrThrow()
        val rotated = PairingImportParser.parse(
            BROWSER_INVITATION_TEST_LINK.replace(
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                Base64.Default.encode(
                    ByteArray(32) {
                        1
                    },
                ).dropLast(1),
            ),
        ).getOrThrow()
        val otherApplication = PairingImportParser.parse(
            BROWSER_INVITATION_TEST_LINK.replace("viewer.example.test", "other.example.test"),
        ).getOrThrow()
        assertNotEquals(original.hostId, rotated.hostId)
        assertNotEquals(original.hostId, otherApplication.hostId)
    }

    @Test
    fun loopbackApplicationCanOmitItsSameOriginRelay() {
        val link = BROWSER_INVITATION_TEST_LINK.substringBefore(
            "&relay=",
        ).replace("https://viewer.example.test/screen/", "http://127.0.0.1:8080/")
        val parsed = PairingImportParser.parse(link).getOrThrow()
        assertEquals("http://127.0.0.1:8080", parsed.browserScreen?.relayOrigin)
    }
}
