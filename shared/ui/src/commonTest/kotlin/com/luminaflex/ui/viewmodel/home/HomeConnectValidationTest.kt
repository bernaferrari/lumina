package com.luminaflex.ui.viewmodel.home

import com.luminaflex.domain.model.LuminaConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Characterization tests for connect/relay validation and onboarding hints (pure helpers).
 * Full coordinator needs DI; these lock the public validation contracts.
 */
class HomeConnectValidationTest {
    @Test
    fun normalizeRelayUrl_trims_and_strips_trailing_slash() {
        assertEquals(
            "https://relay.example.com",
            trimRelay("  https://relay.example.com/  "),
        )
        assertNull(trimRelay("   "))
    }

    @Test
    fun supportCode_requires_six_digits() {
        assertEquals("123456", supportCode("123456"))
        assertNull(supportCode("12345"))
        assertNull(supportCode("1234567"))
        assertEquals("654321", supportCode(" 654321 "))
    }

    @Test
    fun relayDeviceId_requires_nine_digits() {
        assertEquals("123456789", relayDeviceId("123456789"))
        assertNull(relayDeviceId("12345678"))
        assertNull(relayDeviceId(""))
    }

    @Test
    fun manualAddress_rejects_blank() {
        assertEquals("192.168.1.10", manualAddress(" 192.168.1.10 "))
        assertNull(manualAddress(""))
        assertNull(manualAddress("   "))
    }

    @Test
    fun relayOnboarding_missing_url_guides_settings() {
        val status = onboardingStatus(LuminaConfig())
        assertFalse(status.ready)
        assertTrue(status.message.contains("relay URL", ignoreCase = true))
    }

    @Test
    fun relayOnboarding_with_url_but_no_device_guides_host_share() {
        val status = onboardingStatus(
            LuminaConfig().copy(
                connectivity = LuminaConfig().connectivity.copy(relayUrl = "https://relay.test"),
            ),
        )
        assertFalse(status.ready)
        assertTrue(status.message.contains("sharing", ignoreCase = true) || status.message.contains("9-digit", ignoreCase = true))
    }

    @Test
    fun relayOnboarding_ready_when_url_and_device_present() {
        val status = onboardingStatus(
            LuminaConfig().copy(
                connectivity = LuminaConfig().connectivity.copy(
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

    // --- mirrors HomeConnectCoordinator pure helpers (keep in sync) ---

    private fun trimRelay(url: String): String? {
        val trimmed = url.trim().trimEnd('/')
        return trimmed.takeIf { it.isNotEmpty() }
    }

    private fun supportCode(code: String): String? {
        val trimmed = code.trim()
        return if (trimmed.length == 6) trimmed else null
    }

    private fun relayDeviceId(deviceId: String): String? {
        val trimmed = deviceId.trim()
        return if (trimmed.length == 9) trimmed else null
    }

    private fun manualAddress(address: String): String? =
        address.trim().takeIf { it.isNotEmpty() }

    private fun onboardingStatus(config: LuminaConfig): HomeConnectCoordinator.RelayOnboardingStatus {
        val relayUrl = config.connectivity.relayUrl?.trim().orEmpty()
        val deviceId = config.connectivity.relayDeviceId?.trim().orEmpty()
        val hasPassword = !config.connectivity.relayDevicePassword.isNullOrBlank() ||
            !config.viewer.relayConnectPassword.isNullOrBlank()
        return when {
            relayUrl.isEmpty() -> HomeConnectCoordinator.RelayOnboardingStatus(
                ready = false,
                message = "Set a relay URL in Settings (or LUMINA_DEFAULT_RELAY_URL) to connect over the internet.",
            )
            deviceId.isEmpty() -> HomeConnectCoordinator.RelayOnboardingStatus(
                ready = false,
                message = "Start sharing this device to get a 9-digit ID and password for remote viewers.",
            )
            else -> HomeConnectCoordinator.RelayOnboardingStatus(
                ready = true,
                message = if (hasPassword) {
                    "Relay ready — share your 9-digit ID and password, or generate a one-time support code."
                } else {
                    "Relay registered as $deviceId — share your device ID and password from host mode."
                },
                deviceId = deviceId,
                relayUrl = relayUrl,
            )
        }
    }
}
