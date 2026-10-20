package com.lumina.ui.viewmodel.home

import com.lumina.domain.model.ConnectivitySettings
import com.lumina.domain.model.LuminaConfig
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_add_a_connection_server_in_settings_2
import com.lumina.ui.res.msg_start_sharing_this_computer_then_copy
import com.lumina.ui.text.assertText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Characterization tests for connect/relay validation and onboarding hints.
 *
 * Exercises the REAL pure helpers in [HomeConnectValidation] (which
 * [HomeConnectCoordinator] delegates to) instead of re-implementing them, so any
 * drift in the coordinator's validation surfaces here instead of passing silently.
 */
class HomeConnectValidationTest {
    @Test
    fun removingRelayAlsoRemovesRelayScopedCredentials() {
        val original =
            LuminaConfig(
                connectivity =
                ConnectivitySettings(
                    relayUrl = "https://relay.example.com",
                    relayDeviceId = "123456789",
                    relayDevicePassword = "password",
                    relayDeviceToken = "token",
                    relayEnrollmentToken = "enrollment-secret",
                    relayDeviceName = "My computer",
                ),
            )

        val updated = HomeConnectValidation.withoutRelay(original)

        assertNull(updated.connectivity.relayUrl)
        assertNull(updated.connectivity.relayDeviceId)
        assertNull(updated.connectivity.relayDevicePassword)
        assertNull(updated.connectivity.relayDeviceToken)
        assertNull(updated.connectivity.relayEnrollmentToken)
        assertEquals("My computer", updated.connectivity.relayDeviceName)
    }

    @Test
    fun normalizeRelayUrl_trims_and_strips_trailing_slash() {
        assertEquals(
            "https://relay.example.com",
            HomeConnectValidation.normalizeRelayUrl("  https://relay.example.com/  "),
        )
        assertNull(HomeConnectValidation.normalizeRelayUrl("   "))
        assertNull(HomeConnectValidation.normalizeRelayUrl("relay.example.com"))
        assertNull(HomeConnectValidation.normalizeRelayUrl("ftp://relay.example.com"))
        assertNull(HomeConnectValidation.normalizeRelayUrl("https://"))
        assertNull(HomeConnectValidation.normalizeRelayUrl("https://user:password@relay.example.com"))
    }

    @Test
    fun changingRelayUrl_clears_credentials_from_previous_server() {
        val original =
            LuminaConfig().copy(
                connectivity =
                LuminaConfig().connectivity.copy(
                    relayUrl = "https://old.example.com",
                    relayDeviceId = "123456789",
                    relayDevicePassword = "secret",
                    relayDeviceToken = "token",
                    relayEnrollmentToken = "enrollment-secret",
                ),
            )

        val updated = HomeConnectValidation.withRelayUrl(original, "https://new.example.com")

        assertEquals("https://new.example.com", updated.connectivity.relayUrl)
        assertNull(updated.connectivity.relayDeviceId)
        assertNull(updated.connectivity.relayDevicePassword)
        assertNull(updated.connectivity.relayDeviceToken)
        assertNull(updated.connectivity.relayEnrollmentToken)
    }

    @Test
    fun equivalentRelayUrl_preserves_existing_identity() {
        val original =
            LuminaConfig().copy(
                connectivity =
                LuminaConfig().connectivity.copy(
                    relayUrl = "https://relay.example.com/",
                    relayDeviceId = "123456789",
                    relayDevicePassword = "secret",
                    relayDeviceToken = "token",
                    relayEnrollmentToken = "enrollment-secret",
                ),
            )

        val updated = HomeConnectValidation.withRelayUrl(original, "https://relay.example.com")

        assertEquals("123456789", updated.connectivity.relayDeviceId)
        assertEquals("secret", updated.connectivity.relayDevicePassword)
        assertEquals("token", updated.connectivity.relayDeviceToken)
        assertEquals("enrollment-secret", updated.connectivity.relayEnrollmentToken)
    }

    @Test
    fun supportCode_requires_six_digits() {
        assertEquals("123456", HomeConnectValidation.validateSupportCode("123456"))
        assertNull(HomeConnectValidation.validateSupportCode("12345"))
        assertNull(HomeConnectValidation.validateSupportCode("1234567"))
        assertNull(HomeConnectValidation.validateSupportCode("abcdef"))
        assertNull(HomeConnectValidation.validateSupportCode("１２３４５６"))
        assertEquals("654321", HomeConnectValidation.validateSupportCode(" 654321 "))
    }

    @Test
    fun relayDeviceId_requires_nine_digits() {
        assertEquals("123456789", HomeConnectValidation.validateRelayDeviceId("123456789"))
        assertNull(HomeConnectValidation.validateRelayDeviceId("12345678"))
        assertNull(HomeConnectValidation.validateRelayDeviceId("abcdefghi"))
        assertNull(HomeConnectValidation.validateRelayDeviceId(""))
    }

    @Test
    fun manualAddress_rejects_blank() {
        assertEquals("192.168.1.10", HomeConnectValidation.validateManualAddress(" 192.168.1.10 "))
        assertNull(HomeConnectValidation.validateManualAddress(""))
        assertNull(HomeConnectValidation.validateManualAddress("   "))
    }

    @Test
    fun manualAddressRejectsMalformedNonblankInputBeforePersistence() {
        for (value in listOf(
            "<redacted>",
            "bad host",
            "host/path",
            "host?key=private",
            "host#key=private",
            "user@host",
            "host:0",
            "host:65536",
            "host:",
            "host\u0000",
            "quic://host:4433",
            "host..local",
            "-host",
            "host-",
        )) {
            assertNull(HomeConnectValidation.validateManualAddress(value))
        }
    }

    @Test
    fun manualAddressPreservesNativeAndExplicitProtocolContracts() {
        for (value in listOf(
            "host",
            "office.example.test",
            "office.example.test.",
            "192.0.2.1:5522",
            "[fd7a:115c:a1e0::1]:5522",
            "fd7a:115c:a1e0::1",
            "[fe80::1%en0]:4433",
            "vnc://host:5901",
            "rdp://host:3390",
            "sunshine://host:48000",
            "_office",
            "office_",
            "office_pc",
            "vnc://_studio_:5901",
            "rdp://_studio_:3390",
            "café.local",
            "书房.local",
        )) {
            assertEquals(value, HomeConnectValidation.validateManualAddress("  $value  "))
        }
    }

    @Test
    fun invitationsAndUrlCredentialsCannotEnterTheManualAddressPath() {
        assertNull(
            HomeConnectValidation.validateManualAddress("http://127.0.0.1:63616/#code=123456&device=123456789&key=fixture-private-key"),
        )
        assertNull(HomeConnectValidation.validateManualAddress("vnc://user:password@host:5900"))
        assertNull(HomeConnectValidation.validateManualAddress("https://host/?key=private"))
    }

    @Test
    fun relayOnboarding_missing_url_guides_settings() {
        val status = HomeConnectValidation.relayOnboardingHint(LuminaConfig())
        assertFalse(status.ready)
        assertText(Res.string.msg_add_a_connection_server_in_settings_2, status.message)
    }

    @Test
    fun relayOnboarding_with_url_but_no_device_guides_host_share() {
        val status =
            HomeConnectValidation.relayOnboardingHint(
                LuminaConfig().copy(
                    connectivity = LuminaConfig().connectivity.copy(relayUrl = "https://relay.test"),
                ),
            )
        assertFalse(status.ready)
        assertText(Res.string.msg_start_sharing_this_computer_then_copy, status.message)
    }

    @Test
    fun relayOnboarding_ready_when_url_and_device_present() {
        val status =
            HomeConnectValidation.relayOnboardingHint(
                LuminaConfig().copy(
                    connectivity =
                    LuminaConfig().connectivity.copy(
                        relayUrl = "https://relay.test",
                        relayDeviceId = "123456789",
                        relayDevicePassword = "secret",
                    ),
                ),
            )
        assertTrue(status.ready)
        assertEquals("123456789", status.deviceId)
        assertNotNull(status.relayUrl)
    }

    @Test
    fun hasDefaultRelayConfigured_detects_url() {
        assertFalse(HomeConnectValidation.hasDefaultRelayConfigured(LuminaConfig()))
        assertTrue(
            HomeConnectValidation.hasDefaultRelayConfigured(
                LuminaConfig().copy(
                    connectivity = LuminaConfig().connectivity.copy(relayUrl = "http://127.0.0.1:8080"),
                ),
            ),
        )
    }
}
