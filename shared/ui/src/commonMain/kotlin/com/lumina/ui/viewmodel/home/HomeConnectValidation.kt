package com.lumina.ui.viewmodel.home

import com.lumina.connectivity.relay.relayCredentialOrigin
import com.lumina.connectivity.util.parseProtocolComputerAddress
import com.lumina.domain.model.LuminaConfig
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_add_a_connection_server_in_settings_2
import com.lumina.ui.res.msg_ready_start_sharing_then_send_a
import com.lumina.ui.res.msg_start_sharing_this_computer_then_copy
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText

/**
 * Pure connect / relay validation + onboarding rules.
 *
 * Extracted from [HomeConnectCoordinator] so the validation contracts are
 * unit-testable without DI. The coordinator delegates here; do not duplicate
 * this logic elsewhere (e.g. in ViewModel copy helpers).
 */
object HomeConnectValidation {
    /** Trims a valid HTTP(S) relay base URL and strips its trailing slash. */
    fun normalizeRelayUrl(url: String): String? {
        val trimmed = url.trim().trimEnd('/')
        val schemeSeparator = trimmed.indexOf("://")
        if (schemeSeparator <= 0) return null
        val scheme = trimmed.substring(0, schemeSeparator).lowercase()
        if (scheme != "http" && scheme != "https") return null
        val remainder = trimmed.substring(schemeSeparator + 3)
        val authority = remainder.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isBlank() || authority.any(Char::isWhitespace) || '@' in authority) return null
        return trimmed
    }

    /**
     * Applies a relay endpoint without carrying credentials across relay servers.
     * Device identities and tokens are scoped to the relay that issued them.
     */
    fun withRelayUrl(config: LuminaConfig, normalizedRelayUrl: String): LuminaConfig {
        val previousUrl = config.connectivity.relayUrl?.trim()?.trimEnd('/')
        val previousOrigin = relayCredentialOrigin(previousUrl)
        val relayChanged = previousOrigin == null || previousOrigin != relayCredentialOrigin(normalizedRelayUrl)
        val revision = config.connectivity.relayAuthorityRevision
        return config.copy(
            connectivity =
            config.connectivity.copy(
                relayUrl = normalizedRelayUrl,
                relayAuthorityRevision = if (previousUrl == normalizedRelayUrl) revision else revision + 1,
                relayDeviceId = config.connectivity.relayDeviceId.takeUnless { relayChanged },
                relayDevicePassword = config.connectivity.relayDevicePassword.takeUnless { relayChanged },
                relayDeviceToken = config.connectivity.relayDeviceToken.takeUnless { relayChanged },
                relayEnrollmentToken = config.connectivity.relayEnrollmentToken.takeUnless { relayChanged },
            ),
        )
    }

    /** Removes a relay and all credentials scoped to it. */
    fun withoutRelay(config: LuminaConfig): LuminaConfig = config.copy(
        connectivity =
        config.connectivity.copy(
            relayUrl = null,
            relayAuthorityRevision = config.connectivity.relayAuthorityRevision + 1,
            relayDeviceId = null,
            relayDevicePassword = null,
            relayDeviceToken = null,
            relayEnrollmentToken = null,
        ),
    )

    /** Accepts exactly six digits (after trim). */
    fun validateSupportCode(code: String): String? {
        val trimmed = code.trim()
        return if (trimmed.length == 6 && trimmed.all { it in '0'..'9' }) trimmed else null
    }

    /** Accepts exactly nine digits (after trim). */
    fun validateRelayDeviceId(deviceId: String): String? {
        val trimmed = deviceId.trim()
        return if (trimmed.length == 9 && trimmed.all { it in '0'..'9' }) trimmed else null
    }

    /** A manual endpoint contains a computer address, never an invitation or credential. */
    fun validateManualAddress(address: String): String? {
        val value = address.trim()
        val scheme = value.substringBefore("://", "").lowercase()
        val protocol = when (scheme) {
            "" -> "quic"
            "vnc", "rdp", "sunshine" -> scheme
            else -> return null
        }
        val defaultPort = when (protocol) {
            "vnc" -> 5900
            "rdp" -> 3389
            "sunshine" -> 47989
            else -> 4433
        }
        val parsed = parseProtocolComputerAddress(value, protocol, defaultPort) ?: return null
        // The endpoint parser owns IPv6 and port syntax. Preserve local
        // computer labels, including underscores, without admitting URLs.
        if (':' !in parsed.host) {
            val host = parsed.host.removeSuffix(".")
            if (host.length !in 1..253 ||
                host.split('.').any { label ->
                    label.length !in 1..63 ||
                        (!label.first().isLetterOrDigit() && label.first() != '_') ||
                        (!label.last().isLetterOrDigit() && label.last() != '_') ||
                        label.any { !it.isLetterOrDigit() && it !in "-_" }
                }
            ) {
                return null
            }
        }
        return value
    }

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
        return when {
            relayUrl.isEmpty() ->
                RelayOnboardingStatus(
                    ready = false,
                    message = uiText(Res.string.msg_add_a_connection_server_in_settings_2),
                )
            deviceId.isEmpty() ->
                RelayOnboardingStatus(
                    ready = false,
                    message = uiText(Res.string.msg_start_sharing_this_computer_then_copy),
                )
            else ->
                RelayOnboardingStatus(
                    ready = true,
                    message =
                    uiText(Res.string.msg_ready_start_sharing_then_send_a),
                    deviceId = deviceId,
                    relayUrl = relayUrl,
                )
        }
    }

    /** True when a packaged/default relay URL is already present (one less setup step). */
    fun hasDefaultRelayConfigured(config: LuminaConfig): Boolean = !config.connectivity.relayUrl.isNullOrBlank()

    data class RelayOnboardingStatus(val ready: Boolean, val message: UiText, val deviceId: String? = null, val relayUrl: String? = null)
}
