package com.luminaflex.connectivity.pairing

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class PairingImportParserTest {
    private fun link(address: String = "100.107.85.3:4433", certificate: ByteArray = ByteArray(96) { if (it == 0) 0x30 else 1 }, version: Int = 1, credential: String = "secret"): String {
        val json = "{\"version\":$version,\"name\":\"Omarchy\",\"address\":\"$address\",\"certificate\":\"${Base64.UrlSafe.encode(certificate)}\",\"credential\":\"$credential\"}"
        return "lumina://host?data=${Base64.UrlSafe.encode(json.encodeToByteArray())}"
    }

    @Test
    fun parsesPreviewPayloadAndStableIdentity() {
        val parsed = PairingImportParser.parse(link()).getOrThrow()
        assertEquals("Omarchy", parsed.name)
        assertEquals("100.107.85.3", parsed.host)
        assertTrue(parsed.hostId.startsWith("cert_"))
        assertTrue(parsed.credential != null)
        assertEquals(parsed.hostId, PairingImportParser.parse(link()).getOrThrow().hostId)
    }

    @Test
    fun rejectsWrongVersionPrivateKeyMarkerAndOversizedCredential() {
        assertFalse(PairingImportParser.parse(link(version = 2)).isSuccess)
        val privateKey = ByteArray(96) { if (it == 0) 0x30 else 1 }.also { "PRIVATE KEY".encodeToByteArray().copyInto(it, 20) }
        assertFalse(PairingImportParser.parse(link(certificate = privateKey)).isSuccess)
        assertFalse(PairingImportParser.parse(link(credential = "x".repeat(4097))).isSuccess)
    }

    @Test
    fun rejectsMalformedEndpoint() {
        assertFalse(PairingImportParser.parse(link("not an endpoint")).isSuccess)
        assertFalse(PairingImportParser.parse(link("[fd7a:115c:a1e0::1")).isSuccess)
    }
}
