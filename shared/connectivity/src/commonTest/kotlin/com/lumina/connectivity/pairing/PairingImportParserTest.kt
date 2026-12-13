package com.lumina.connectivity.pairing

import com.lumina.domain.model.DeviceTrustPermission
import com.lumina.domain.model.Platform
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
internal val validPairingCertificate = Base64.Default.decode(
    "MIIDDTCCAfWgAwIBAgIUIO2Td/z75HAaY5OGN+1tWr51cg4wDQYJKoZIhvcNAQELBQAwFjEUMBIGA1UEAwwLbHVtaW5hLXRlc3QwHhcNMjYwOT" +
        "E3MDY1ODU5WhcNMjYwOTE5MDY1ODU5WjAWMRQwEgYDVQQDDAtsdW1pbmEtdGVzdDCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBAJmf" +
        "mYCaErDoROyqcYuYqKgfyGNk4zM2KJ4T0otKFci1gh1yNCnt70e2mHZ7BIdDvwNM/Fyv+ZHPc1NRHAC/fbywCWFvdYwHvn1L5izTHQSjKpCOYR" +
        "Ntk8szKm7eU0Sg3569BPJk5SzPA7zjwVYheQ95+gyGlsAQchZcTYnG+KMivOaob1e8vWKSvTw+JSBuMLnX0P9pyGgqlZd534YxsYtrlRw13Jvw" +
        "Kx43hZGmpFNPvOfnCxMX3UJOpKHnjOMeKCHVyq9aE+v463fZmToaC8yiAFFF1+gRbrlI8JskUAHObirdlpmiMc00qFKBh6K+m5mAsa9g9jt4iF" +
        "sGJN+RLokCAwEAAaNTMFEwHQYDVR0OBBYEFH0C291pc316eDdrc9JZgT1K+UjKMB8GA1UdIwQYMBaAFH0C291pc316eDdrc9JZgT1K+UjKMA8G" +
        "A1UdEwEB/wQFMAMBAf8wDQYJKoZIhvcNAQELBQADggEBAA6dDxpJGkrBQGo5ZGbKNHy7inUvUNG8oaUMujT56qrS2cqi5QgXRlHrMPz4Kpjuwj" +
        "zf3a6STXVNxLu+H7D2/yz3n80Q54ura9MQBsdtNJvdb83NqPULyJ+Kazy350F/omMDLxgc/dkpR6P2CO+5h1Ag/w+a5GE6P9TmmCREXp1iLCfy" +
        "2S/+eN894i6L//JbVjgy2w3zv1r25FXkRTB0xCVVSmE8tUCdc0auOxOtjQbZ2OOW0YXstvUM+gR6mT/C6RZdM2IuifkBK2mal3Wzdnz5iYJfsd" +
        "BzruNhTUM+gR6mD+RPutY9HlY+cRHjSf9FgmBqWE0r08uFd9nomlo8dP9dO7Q=",
)

internal fun pairingTestLink(
    address: String? = "100.107.85.3:4433",
    certificate: ByteArray = validPairingCertificate,
    version: Int = 1,
    credential: String = "secret",
    relayDeviceId: String? = null,
    expiresAtEpochMs: Long? = null,
    // Every host export names the enrolled device; null builds a link without one.
    deviceId: String? = "viewer-1",
    permissions: String = "[\"view\"]",
    relayUrl: String? = null,
    relayRoutingPassword: String? = null,
    platform: String? = null,
): String {
    val json =
        "{\"version\":$version,\"name\":\"Omarchy\",\"certificate\":\"${Base64.Default.encode(
            certificate,
        )}\",\"credential\":\"$credential\",\"permissions\":$permissions" +
            (platform?.let { ",\"platform\":\"$it\"" }.orEmpty()) +
            (address?.let { ",\"address\":\"$it\"" }.orEmpty()) +
            (relayDeviceId?.let { ",\"relayDeviceId\":\"$it\"" }.orEmpty()) +
            (deviceId?.let { ",\"deviceId\":\"$it\"" }.orEmpty()) +
            (expiresAtEpochMs?.let { ",\"expiresAtEpochMs\":$it" }.orEmpty()) +
            (relayUrl?.let { ",\"relayUrl\":\"$it\"" }.orEmpty()) +
            (relayRoutingPassword?.let { ",\"relayRoutingPassword\":\"$it\"" }.orEmpty()) + "}"
    return "lumina://host?data=${Base64.UrlSafe.encode(json.encodeToByteArray())}"
}

class PairingImportParserTest {
    // Pairing v2: the QR code carries the certificate's fingerprint, not the certificate.
    private val compact = "lumina://pair?n=omarchy&a=192.168.0.169%3A4434" +
        "&f=SnMDFPd7s-yqOELbJQc6V11uzWZwiJ9sXqG-8zQNsSw&c=k3y%2Bcred%2Fential%3D&d=phone-1&p=view%2Cinput"

    @Test
    fun compactAndRelayInvitationsIdentifyTheSameDesktopPlatform() {
        for ((os, expected) in listOf("macos" to Platform.MACOS, "windows" to Platform.WINDOWS, "linux" to Platform.LINUX)) {
            assertEquals(expected, PairingImportParser.parse("$compact&o=$os").getOrThrow().platform)
            val relay = pairingTestLink(platform = os, relayDeviceId = "123456789")
            assertEquals(expected, PairingImportParser.parse(relay).getOrThrow().platform)
        }
    }

    @Test
    fun compactLinkPinsTheFingerprintAndIsSmall() {
        assertTrue(compact.length < 220)
        val parsed = PairingImportParser.parse(compact).getOrThrow()
        assertEquals("omarchy", parsed.name)
        assertEquals("192.168.0.169", parsed.host)
        assertEquals(4434, parsed.port)
        assertEquals("k3y+cred/ential=", parsed.credential)
        assertEquals("phone-1", parsed.deviceId)
        assertEquals(32, parsed.pin.size)
        assertEquals("cert_" + parsed.fingerprint, parsed.hostId)
        assertEquals(64, parsed.fingerprint.length)
    }

    @Test
    fun compactLinkRejectsABadFingerprintOrScope() {
        assertTrue(PairingImportParser.parse(compact.replace("&f=SnMD", "&f=xx")).isFailure)
        assertTrue(PairingImportParser.parse(compact.replace("view%2Cinput", "root")).isFailure)
        assertTrue(PairingImportParser.parse(compact.replace("&c=k3y%2Bcred%2Fential%3D", "")).isFailure)
    }

    @Test
    fun everyScopeTheHostExportsIsImported() {
        // lumina-host-agent --export-pairing with --allow-app-launch --allow-theme
        // --allow-system --pairing-allow-tunnels writes exactly these names.
        val all = "view,input,clipboard,file_transfer,app_launch,theme,system,tunnels"
        val parsed = PairingImportParser.parse(compact.replace("view%2Cinput", all.replace(",", "%2C"))).getOrThrow()
        assertEquals(
            setOf(
                DeviceTrustPermission.VIEW,
                DeviceTrustPermission.INPUT,
                DeviceTrustPermission.CLIPBOARD,
                DeviceTrustPermission.FILE_TRANSFER,
                DeviceTrustPermission.APP_LAUNCH,
                DeviceTrustPermission.THEME,
                DeviceTrustPermission.SYSTEM_ACTIONS,
                DeviceTrustPermission.TUNNELS,
            ),
            parsed.permissions,
        )
        val json = PairingImportParser.parse(pairingTestLink(permissions = "[\"view\",\"theme\",\"admin\"]")).getOrThrow()
        assertEquals(
            setOf(DeviceTrustPermission.VIEW, DeviceTrustPermission.THEME, DeviceTrustPermission.ADMINISTRATION),
            json.permissions,
        )
        assertEquals(DeviceTrustPermission.SYSTEM_ACTIONS, DeviceTrustPermission.fromScope("SYSTEM_ACTIONS"))
        assertEquals(null, DeviceTrustPermission.fromScope("root"))
    }

    @Test
    fun ownerInvitationCanUseOnlyARelayRouteAndExpiresWithGuidance() {
        val link = pairingTestLink(
            address = null,
            relayDeviceId = "123456789",
            expiresAtEpochMs = 3000,
            deviceId = "owner-invitation",
            relayUrl = "https://relay.example.test",
            relayRoutingPassword = "routing-password",
        )
        val parsed = PairingImportParser.parse(link, nowEpochMs = 1000).getOrThrow()
        assertFalse(parsed.directP2P)
        assertEquals("", parsed.host)
        assertEquals("123456789", parsed.relayDeviceId)
        assertEquals("https://relay.example.test", parsed.relayUrl)
        assertEquals("routing-password", parsed.relayRoutingPassword)
        assertEquals(3000L, parsed.expiresAtEpochMs)
        assertTrue(PairingImportParser.parse(link, nowEpochMs = 3000).exceptionOrNull()?.message?.contains("Invitation expired") == true)
        assertFalse(PairingImportParser.parse(pairingTestLink(address = null), nowEpochMs = 1000).isSuccess)
        assertFalse(
            PairingImportParser.parse(
                pairingTestLink(address = null, relayDeviceId = "123456789", relayRoutingPassword = "secret"),
                nowEpochMs = 1000,
            ).isSuccess,
        )
    }

    @Test
    fun pairedRelayRoutingKeepsCertificateIdentityAndRejectsMalformedCodes() {
        val direct = PairingImportParser.parse(pairingTestLink()).getOrThrow()
        val relay = PairingImportParser.parse(pairingTestLink(relayDeviceId = "123456789")).getOrThrow()
        assertEquals(direct.hostId, relay.hostId)
        assertEquals("123456789", relay.relayDeviceId)
        for (invalid in listOf("123", "12345678a", "1234567890")) {
            assertFalse(PairingImportParser.parse(pairingTestLink(relayDeviceId = invalid)).isSuccess)
        }
    }

    @Test
    fun parsesPreviewPayloadAndStableIdentity() {
        val parsed = PairingImportParser.parse(pairingTestLink()).getOrThrow()
        assertEquals("Omarchy", parsed.name)
        assertEquals("100.107.85.3", parsed.host)
        assertTrue(parsed.hostId.startsWith("cert_"))
        assertTrue(parsed.credential != null)
        assertEquals(parsed.hostId, PairingImportParser.parse(pairingTestLink()).getOrThrow().hostId)
        assertTrue(assertNotNull(parsed.certificateDer).size > 500)
    }

    @Test
    fun acceptsHostExportWithoutOuterBase64PaddingAndStandardCertificateEncoding() {
        val encoded = pairingTestLink().removePrefix("lumina://host?data=").trimEnd('=')
        val parsed = PairingImportParser.parse("lumina://host?data=$encoded").getOrThrow()
        assertTrue(assertNotNull(parsed.certificateDer).size > 500)
    }

    @Test
    fun acceptsPerDeviceHostExportAndItsPermissionNames() {
        // Matches lumina-host-agent --export-pairing --pairing-device-id.
        val json = """
            {
                "version":1, "name":"Omarchy", "address":"192.0.2.1:4433",
                "certificate":"${Base64.Default.encode(validPairingCertificate)}",
                "credential":"test-credential", "deviceId":"viewer-1", "deviceName":"My laptop",
                "permissions":["view","input","clipboard","file_transfer"]
            }
        """.trimIndent()
        val link = "lumina://host?data=${Base64.UrlSafe.encode(json.encodeToByteArray()).trimEnd('=')}"
        val parsed = PairingImportParser.parse(link).getOrThrow()
        assertEquals("viewer-1", parsed.deviceId)
        assertEquals(
            setOf(
                DeviceTrustPermission.VIEW,
                DeviceTrustPermission.INPUT,
                DeviceTrustPermission.CLIPBOARD,
                DeviceTrustPermission.FILE_TRANSFER,
            ),
            parsed.permissions,
        )
        val legacyCase = json.replace("\"view\"", "\"VIEW\"").replace("\"input\"", "\"INPUT\"")
        val legacyLink = "lumina://host?data=${Base64.UrlSafe.encode(legacyCase.encodeToByteArray())}"
        assertEquals(parsed.permissions, PairingImportParser.parse(legacyLink).getOrThrow().permissions)
        // Like the host's permissions_for_scopes, an unknown scope grants nothing
        // and does not invalidate the rest of the pairing.
        val unknownPermission = json.replace("file_transfer", "unrecognized_access")
        assertEquals(
            setOf(DeviceTrustPermission.VIEW, DeviceTrustPermission.INPUT, DeviceTrustPermission.CLIPBOARD),
            PairingImportParser.parse(
                "lumina://host?data=${Base64.UrlSafe.encode(unknownPermission.encodeToByteArray())}",
            ).getOrThrow().permissions,
        )
    }

    @Test
    fun compactLinkRejectsEveryRepeatedFieldLikeTheHost() {
        val repeats = listOf(
            "n" to "other",
            "a" to "192.0.2.9%3A4433",
            "f" to "SnMDFPd7s-yqOELbJQc6V11uzWZwiJ9sXqG-8zQNsSw",
            "c" to "other",
            "d" to "phone-1",
            "p" to "view",
        )
        for (field in repeats) {
            val error = PairingImportParser.parse("$compact&${field.first}=${field.second}").exceptionOrNull()
            assertNotNull(error, "accepted a repeated ${field.first}")
            assertEquals(
                "This pairing link repeats the \"${field.first}\" field. Create a new pairing on the computer.",
                error.message,
            )
        }
        // A repeated field earlier in the link is caught too, not only a trailing one.
        assertTrue(PairingImportParser.parse(compact.replace("&d=phone-1", "&d=attacker&d=phone-1")).isFailure)
    }

    @Test
    fun compactLinkWithoutADeviceIdentityIsAClearImportError() {
        val expected = "This pairing link has no device identity. Create a new pairing on the computer."
        for (replacement in listOf("", "&d=", "&d=%20")) {
            val link = compact.replace("&d=phone-1", replacement)
            assertEquals(expected, PairingImportParser.parse(link).exceptionOrNull()?.message, link)
        }
        for (reserved in listOf("legacy", "anonymous")) {
            assertEquals(
                "This pairing link uses a reserved device identity. Create a new pairing on the computer.",
                PairingImportParser.parse(compact.replace("&d=phone-1", "&d=$reserved")).exceptionOrNull()?.message,
            )
        }
    }

    @Test
    fun profileLinkWithoutADeviceIdentityIsAClearImportError() {
        for (deviceId in listOf(null, "", "  ")) {
            assertEquals(
                "This pairing link has no device identity. Create a new pairing on the computer.",
                PairingImportParser.parse(pairingTestLink(deviceId = deviceId)).exceptionOrNull()?.message,
            )
        }
        assertEquals(
            "This pairing link uses a reserved device identity. Create a new pairing on the computer.",
            PairingImportParser.parse(pairingTestLink(deviceId = "legacy")).exceptionOrNull()?.message,
        )
    }

    @Test
    fun scopeListsFollowTheHostBoundOfSixteenEntries() {
        // The host enrolls up to MAX_SCOPES (16) entries; duplicates and names this app
        // does not know count toward that bound but grant nothing extra.
        val sixteen = List(MAX_PAIRING_SCOPES) { if (it % 2 == 0) "view" else "future_scope_$it" }
        val parsed = PairingImportParser.parse(compact.replace("view%2Cinput", sixteen.joinToString("%2C"))).getOrThrow()
        assertEquals(setOf(DeviceTrustPermission.VIEW), parsed.permissions)
        val json = PairingImportParser.parse(
            pairingTestLink(permissions = sixteen.joinToString(",", "[", "]") { "\"$it\"" }),
        ).getOrThrow()
        assertEquals(setOf(DeviceTrustPermission.VIEW), json.permissions)

        val tooMany = "This pairing link lists too many permissions. Create a new pairing on the computer."
        val seventeen = List(MAX_PAIRING_SCOPES + 1) { "view" }
        assertEquals(
            tooMany,
            PairingImportParser.parse(compact.replace("view%2Cinput", seventeen.joinToString("%2C"))).exceptionOrNull()?.message,
        )
        assertEquals(
            tooMany,
            PairingImportParser.parse(pairingTestLink(permissions = seventeen.joinToString(",", "[", "]") { "\"$it\"" }))
                .exceptionOrNull()?.message,
        )
    }

    @Test
    fun scopesMatchTheHostAliasesAndNeedOneRecognisedPermission() {
        val aliases = PairingImportParser.parse(compact.replace("view%2Cinput", "view%2Cfiles%2Cfile_access")).getOrThrow()
        assertEquals(setOf(DeviceTrustPermission.VIEW, DeviceTrustPermission.FILE_TRANSFER), aliases.permissions)
        val nothing = "This pairing link grants no permission this app recognizes. Update the app or create a new pairing."
        assertEquals(nothing, PairingImportParser.parse(compact.replace("view%2Cinput", "root")).exceptionOrNull()?.message)
        assertEquals(nothing, PairingImportParser.parse(pairingTestLink(permissions = "[]")).exceptionOrNull()?.message)
        // A missing scope list still means the least privilege, view only.
        assertEquals(
            setOf(DeviceTrustPermission.VIEW),
            PairingImportParser.parse(compact.replace("&p=view%2Cinput", "")).getOrThrow().permissions,
        )
    }

    @Test
    fun profileLinkCredentialRejectsControlCharactersLikeTheHost() {
        assertFalse(PairingImportParser.parse(pairingTestLink(credential = "sec\\u0007ret")).isSuccess)
    }

    @Test
    fun profileLinkWithARepeatedJsonKeyKeepsTheHostsReading() {
        // The host's --check-pairing reads the payload with serde_json::Value, where the
        // last duplicate key wins; this parser must not read the other one.
        val json = """
            {"version":1,"name":"Omarchy","address":"192.0.2.1:4433",
            "certificate":"${Base64.Default.encode(validPairingCertificate)}",
            "credential":"test-credential","deviceId":"first","deviceId":"second","permissions":["view"]}
        """.trimIndent()
        val result = PairingImportParser.parse("lumina://host?data=${Base64.UrlSafe.encode(json.encodeToByteArray())}")
        assertEquals("second", result.getOrThrow().deviceId)
    }

    @Test
    fun rejectsWrongVersionPrivateKeyMarkerAndOversizedCredential() {
        assertFalse(PairingImportParser.parse(pairingTestLink(version = 2)).isSuccess)
        val privateKey = ByteArray(96) { if (it == 0) 0x30 else 1 }.also { "PRIVATE KEY".encodeToByteArray().copyInto(it, 20) }
        assertFalse(PairingImportParser.parse(pairingTestLink(certificate = privateKey)).isSuccess)
        assertFalse(PairingImportParser.parse(pairingTestLink(credential = "x".repeat(4097))).isSuccess)
    }

    @Test
    fun rejectsMalformedEndpoint() {
        assertFalse(PairingImportParser.parse(pairingTestLink("not an endpoint")).isSuccess)
        assertFalse(PairingImportParser.parse(pairingTestLink("[fd7a:115c:a1e0::1")).isSuccess)
    }
}
