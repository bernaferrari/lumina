package com.lumina.desktop

import com.lumina.domain.model.ConnectivitySettings
import com.lumina.domain.model.FeatureFlags
import com.lumina.domain.model.LuminaConfig
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.io.path.createTempDirectory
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
    fun incompleteRelayCannotBlockTheDirectListener() {
        val configured = ConnectivitySettings(relayUrl = "https://relay.example", relayDeviceId = "123456789")
        assertEquals(null, configured.registeredDesktopRelay())
        assertEquals(null, configured.copy(relayDeviceToken = " ").registeredDesktopRelay())
        val registered = configured.copy(relayDeviceToken = "token")
        assertEquals(registered, registered.registeredDesktopRelay())
        assertEquals(null, registered.copy(relayDeviceId = null).registeredDesktopRelay())
        assertEquals(null, registered.copy(relayDeviceId = "malformed").registeredDesktopRelay())
        assertEquals(null, registered.copy(relayUrl = null).registeredDesktopRelay())
    }

    @Test
    fun pairingDoesNotAdvertiseARegistrationAddedOrChangedAfterLaunch() {
        val settings = ConnectivitySettings(
            relayUrl = "https://relay.example",
            relayDeviceId = "123456789",
            relayDeviceToken = "token",
        )
        val route = DesktopRelayRoute(settings.relayUrl, settings.relayDeviceId)
        assertEquals(settings.relayDeviceId, route.matchingId(settings))
        assertEquals(null, DesktopRelayRoute(null, null).matchingId(settings))
        assertEquals(null, route.matchingId(settings.copy(relayDeviceId = "987654321")))
        assertEquals(null, route.matchingId(settings.copy(relayUrl = "https://other.example")))
        assertEquals(null, route.matchingId(settings.copy(relayDeviceToken = null)))
    }

    @Test
    fun linuxServiceExportsTheRoutingPasswordByFileAndOnlyShowsItsConfiguredRoute() {
        val runtime = createTempDirectory("lumina-sharing-test").toFile()
        try {
            val settings = ConnectivitySettings(
                relayUrl = "https://relay.example",
                relayDeviceId = "123456789",
                relayDeviceToken = "token",
                relayDevicePassword = "routing-only",
            )
            assertTrue(linuxRoutingArguments(runtime, null).isEmpty())
            assertTrue(linuxRoutingArguments(runtime, settings.copy(relayDevicePassword = " ")).isEmpty())
            val file = File(runtime, "relay-routing-password")
            assertEquals(listOf("--relay-routing-password-file", file.path), linuxRoutingArguments(runtime, settings))
            assertEquals("routing-only", file.readText())
            val config = File(runtime, "config.json")
            assertEquals(null, linuxSharingRelay(config))
            config.writeText("""{"arguments":["--require-pairing"]}""")
            assertEquals(null, linuxSharingRelay(config))
            config.writeText("""{"arguments":["--relay","https://relay.example","--relay-device-id","123456789"]}""")
            assertEquals("123456789", linuxSharingRelay(config)?.matchingId(settings))
            assertEquals(null, linuxSharingRelay(config)?.matchingId(settings.copy(relayDeviceId = "987654321")))
        } finally {
            runtime.deleteRecursively()
        }
    }

    @Test
    fun readinessWaitsForTheListenerAndPropagatesChildExit() = runBlocking {
        var polls = 0
        awaitSharingReadiness { ++polls == 2 }
        assertEquals(2, polls)
        val failure = assertFailsWith<IllegalStateException> {
            awaitSharingReadiness { error("child exited") }
        }
        assertEquals("child exited", failure.message)
    }

    @Test
    fun aListeningHostMayStillNeedMacPermissions() {
        fun warning(json: String) = hostReadinessWarning(Json.parseToJsonElement(json).jsonObject)
        assertEquals(null, warning("""{"videoState":"ready"}"""))
        assertTrue(warning("""{"videoState":"failed"}""")!!.contains("capture failed"))
        val both = warning("""{"screenCaptureAllowed":false,"postEventsAllowed":false}""")!!
        assertTrue("Recording" in both && "Accessibility" in both)
        assertTrue("Recording" !in warning("""{"screenCaptureAllowed":true,"postEventsAllowed":false}""")!!)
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
