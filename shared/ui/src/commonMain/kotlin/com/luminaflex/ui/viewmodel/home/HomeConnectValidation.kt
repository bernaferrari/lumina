package com.luminaflex.ui.viewmodel.home

import com.luminaflex.domain.model.LuminaConfig

/**
 * Pure connect / relay validation + onboarding rules.
 *
 * Extracted from [HomeConnectCoordinator] so the validation contracts are
 * unit-testable without DI. The coordinator delegates here; do not duplicate
 * this logic elsewhere (e.g. in ViewModel copy helpers).
 */
object HomeConnectValidation {
    /** Trims and strips a trailing slash; null when the result is empty. */
    fun normalizeRelayUrl(url: String): String? {
        val trimmed = url.trim().trimEnd('/')
        return trimmed.takeIf { it.isNotEmpty() }
    }

    /** Accepts exactly six digits (after trim). */
    fun validateSupportCode(code: String): String? {
        val trimmed = code.trim()
        return if (trimmed.length == 6) trimmed else null
    }

    /** Accepts exactly nine digits (after trim). */
    fun validateRelayDeviceId(deviceId: String): String? {
        val trimmed = deviceId.trim()
        return if (trimmed.length == 9) trimmed else null
    }

    /** Rejects blank manual addresses. */
    fun validateManualAddress(address: String): String? = address.trim().takeIf { it.isNotEmpty() }

    /**
     * Relay readiness line for Settings / host-share UX. Drives the [RelayOnboardingStatus]
     * surfaced to the user: needs URL → needs a shared device → ready.
     */
    fun relayOnboardingHint(config: LuminaConfig): RelayOnboardingStatus {
        val relayUrl =
            config.connectivity.relayUrl
                ?.trim()
                .orEmpty()
        val deviceId =
            config.connectivity.relayDeviceId
                ?.trim()
                .orEmpty()
        val hasPassword =
            !config.connectivity.relayDevicePassword.isNullOrBlank() ||
                !config.viewer.relayConnectPassword.isNullOrBlank()
        return when {
            relayUrl.isEmpty() ->
                RelayOnboardingStatus(
                    ready = false,
                    message = "Set a relay URL in Settings (or LUMINA_DEFAULT_RELAY_URL) to connect over the internet.",
                )
            deviceId.isEmpty() ->
                RelayOnboardingStatus(
                    ready = false,
                    message = "Start “Share this computer” once to get a 9-digit ID and password — no terminal required.",
                )
            else ->
                RelayOnboardingStatus(
                    ready = true,
                    message =
                    if (hasPassword) {
                        "Ready: share ID $deviceId and password, or a one-time support code / QR link."
                    } else {
                        "Relay registered as $deviceId — open host mode to reveal the password for viewers."
                    },
                    deviceId = deviceId,
                    relayUrl = relayUrl,
                )
        }
    }

    /** True when a packaged/default relay URL is already present (one less setup step). */
    fun hasDefaultRelayConfigured(config: LuminaConfig): Boolean = !config.connectivity.relayUrl.isNullOrBlank()

    data class RelayOnboardingStatus(val ready: Boolean, val message: String, val deviceId: String? = null, val relayUrl: String? = null)
}
