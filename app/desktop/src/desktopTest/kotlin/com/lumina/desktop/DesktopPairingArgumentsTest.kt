package com.lumina.desktop

import com.lumina.domain.model.ConnectivitySettings
import com.lumina.domain.model.FeatureFlags
import com.lumina.domain.model.LuminaConfig
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopPairingArgumentsTest {
    @Test
    fun relayInvitationKeepsRoutingCredentialsSeparateFromEndpointAuthority() {
        val arguments = desktopPairingArguments(
            File("private-sharing"),
            "computer:4433",
            File("invitation.lumina"),
            LuminaConfig(
                connectivity = ConnectivitySettings(
                    relayDeviceId = "123456789",
                    relayUrl = "https://relay.example",
                    relayDevicePassword = "routing-only-secret",
                ),
                features = FeatureFlags(hostAllowAppLaunch = true, hostAllowSystem = true),
            ),
        )
        fun argument(flag: String) = arguments[arguments.indexOf(flag) + 1]
        assertEquals("123456789", argument("--relay-device-id"))
        assertEquals("https://relay.example", argument("--relay"))
        assertEquals(File("private-sharing/relay-routing-password").path, argument("--relay-routing-password-file"))
        assertTrue("routing-only-secret" !in arguments)
        assertTrue("--device-password-file" !in arguments && "--device-password" !in arguments)
        assertTrue(argument("--pairing-device-id").startsWith("viewer-"))
        assertTrue("--require-pairing" in arguments && "--allow-app-launch" in arguments && "--allow-system" in arguments)
        assertTrue("--allow-theme" !in arguments)
    }

    @Test
    fun directInvitationHasNoRelayOrLegacyCredential() {
        val arguments = desktopPairingArguments(File("sharing"), "computer:4433", File("invitation.lumina"), LuminaConfig())
        assertTrue(arguments.none { it.startsWith("--relay") || it.startsWith("--device-password") })
        assertTrue(arguments.none { it.startsWith("--allow-") })
    }

    @Test
    fun malformedRoutingIdentityCannotBeExportedAsAnInvitation() {
        for (id in listOf("12345678", "1234567890", "12345678x")) {
            assertFailsWith<IllegalArgumentException> {
                desktopPairingArguments(
                    File("sharing"),
                    "computer:4433",
                    File("invitation.lumina"),
                    LuminaConfig(connectivity = ConnectivitySettings(relayDeviceId = id)),
                )
            }
        }
    }
}
