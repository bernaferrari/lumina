package com.lumina.ui.viewmodel

import com.lumina.connectivity.resolver.RouteResolutionException
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.ui.res.*
import com.lumina.ui.res.Res
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import org.jetbrains.compose.resources.StringResource

/**
 * User-friendly connection-failure copy. Classification itself lives in the engine's
 * single sniffer ([RustBridgeErrorMapping.classify]); this only maps the resulting
 * [ConnectionFailureKind] to the actionable messages surfaced via
 * [SessionUiState.errorMessage].
 */
internal fun classifyConnectionError(
    error: Throwable,
    transport: TransportType? = null,
    /** A Screen Sharing / VNC computer, and whether it's a Mac: a refusal there has its own fix. */
    vnc: Boolean = false,
    mac: Boolean = false,
): String {
    if (error is com.lumina.engine.runtime.RuntimeIdentityGateException) {
        return error.message?.takeIf(String::isNotBlank) ?: ConnectionErrorMessages.APP_UPDATE_REQUIRED
    }
    (error as? RouteResolutionException)?.detail?.let { return it }
    if ((transport == TransportType.VNC || transport == TransportType.RDP) &&
        error is com.lumina.engine.rust.FfiException &&
        error.code == "InvalidInput"
    ) {
        error.message?.takeIf(String::isNotBlank)?.let { return it }
    }
    return when (RustBridgeErrorMapping.classify(error)) {
        ConnectionFailureKind.Auth -> when (transport) {
            TransportType.QUIC,
            TransportType.WEBRTC,
            TransportType.WEBTRANSPORT,
            TransportType.MOQ,
            -> ConnectionErrorMessages.PAIRING_REQUIRED
            else -> ConnectionErrorMessages.AUTH_FAILED
        }
        ConnectionFailureKind.Relay -> ConnectionErrorMessages.RELAY_ERROR
        ConnectionFailureKind.Timeout -> ConnectionErrorMessages.NETWORK_TIMEOUT
        ConnectionFailureKind.Refused -> when {
            mac -> ConnectionErrorMessages.MAC_SCREEN_SHARING_OFF
            vnc -> ConnectionErrorMessages.VNC_REFUSED
            else -> ConnectionErrorMessages.CONNECTION_REFUSED
        }
        ConnectionFailureKind.HostNotFound -> ConnectionErrorMessages.HOST_NOT_FOUND
        is ConnectionFailureKind.Negotiation -> (error as? com.lumina.engine.rust.FfiException)?.message
            ?.takeIf(String::isNotBlank) ?: ConnectionErrorMessages.NEGOTIATION
        // Unsupported certificates, unreachable routes and generic transport blips
        // have no dedicated copy — they read as a plain "couldn't connect".
        ConnectionFailureKind.Unsupported,
        ConnectionFailureKind.Unreachable,
        ConnectionFailureKind.Transient,
        is ConnectionFailureKind.Unknown,
        -> ConnectionErrorMessages.GENERIC
    }
}

internal fun sunshinePreferredCodec(serverFlags: UInt, decoderCodecs: Set<String>): String? {
    val advertised = buildSet {
        if ((serverFlags and 0x0001_0000u) != 0u) add("av1")
        if ((serverFlags and 0x0000_0100u) != 0u) add("hevc")
        if ((serverFlags and 0x0000_0001u) != 0u) add("h264")
    }
    return listOf("av1", "hevc", "h264").firstOrNull { it in advertised && it in decoderCodecs }
}

internal object ConnectionErrorMessages {
    const val APP_UPDATE_REQUIRED = "Update or reinstall Lumina, then try again."
    const val HOST_NOT_FOUND = "Host not found — check the address and try again"
    const val MAC_SCREEN_SHARING_OFF =
        "This Mac isn’t accepting Screen Sharing. On the Mac, open System Settings › General › Sharing, " +
            "turn on Screen Sharing, then try again."
    const val VNC_REFUSED = "This computer isn’t accepting screen sharing. Turn on its VNC server, then try again."
    const val CONNECTION_REFUSED = "Connection refused — is Lumina running on the remote computer?"
    const val AUTH_FAILED = "Authentication failed — check your password"
    const val PAIRING_REQUIRED =
        "This computer doesn’t accept this device’s pairing. A new pairing link expires if it isn’t used within 10 minutes. " +
            "Pair again from Lumina on that computer."
    const val NETWORK_TIMEOUT = "Network timeout — check your internet connection"
    const val RELAY_ERROR = "Couldn’t reach the connection server. It may be down; try again in a moment."
    const val GENERIC = "Couldn’t connect. Check that the other device is online."
    const val NEGOTIATION = "Video settings are incompatible. Update the host and try again."
    const val FINGERPRINT_MISMATCH = "Host certificate fingerprint mismatch."
    const val INTERRUPTED = "Connection interrupted"
    const val INTERRUPTED_CHECK = "Connection interrupted. Check your connection and try again."
}

/**
 * A typed address worth asking Sunshine about: a bare host name or IP, or one on Sunshine's
 * own port. Paired computers, VNC/RDP endpoints and other ports are left alone.
 */
internal fun plainSunshineCandidate(hostId: String): String? {
    val value = hostId.trim()
    if (value.isEmpty() || "://" in value || value.startsWith("cert_") || value.any { it.isWhitespace() || it == '/' }) return null
    if (value.startsWith('[')) return value.takeIf { it.endsWith(']') }
    return when (value.count { it == ':' }) {
        0 -> value
        // Sunshine's ports, including its web page (47990) that people often copy.
        1 -> value.substringBefore(':').takeIf { value.substringAfter(':') in setOf("47984", "47989", "47990", "48010") }
        else -> null
    }
}

/**
 * The N06 consent gate, applied where companion snapshots cross into UI state:
 * without per-computer consent, every notification's summary and body are
 * replaced with empty strings BEFORE any reducer-surfaced UI can see them.
 * Ids and app names stay (so the indicator's count and the inbox's app rows
 * keep working), and a snapshot with nothing to strip is returned as-is.
 */
internal fun DesktopCompanionSnapshot.withoutNotificationContent(): DesktopCompanionSnapshot =
    if (notifications.none { it.summary.isNotBlank() || it.body.isNotBlank() }) {
        this
    } else {
        copy(notifications = notifications.map { it.copy(summary = "", body = "") })
    }

/** [withoutNotificationContent] unless consent was given; the snapshot boundary every reduce applies. */
internal fun DesktopCompanionSnapshot.withNotificationContentConsent(contentEnabled: Boolean): DesktopCompanionSnapshot =
    if (contentEnabled) this else withoutNotificationContent()

/**
 * Video starts ON only for a genuinely new session — a different host, or the
 * session kind flipping between companion and full (RVW-D). Reconnect attempts
 * and retries of the same session keep the person's explicit choice, so video
 * turned off stays off across a reconnect until they turn it back on (the
 * stream start path no-ops while sunshineVideoEnabled is false).
 */
internal fun nextSunshineVideoEnabled(
    previousValue: Boolean,
    previousHostId: String,
    nextHostId: String,
    previousCompanionMode: Boolean,
    nextCompanionMode: Boolean,
    reconnecting: Boolean,
): Boolean = if (reconnecting || (previousHostId == nextHostId && previousCompanionMode == nextCompanionMode)) {
    previousValue
} else {
    true
}

/** A Lumina host that hasn't paired with this device; the connect dialog explains how. */
internal const val NOT_PAIRED_MESSAGE =
    "This computer hasn’t paired with this device yet. On it, click Lumina in the bar, turn sharing on, " +
        "and scan the code with your phone’s camera. You only do this once."

/** Lumina's wording for the connection failures [classifyConnectionError] and the session report. */
private val connectionErrorTexts: Map<String, StringResource> by lazy {
    mapOf(
        ConnectionErrorMessages.APP_UPDATE_REQUIRED to Res.string.msg_conn_app_update_required,
        ConnectionErrorMessages.HOST_NOT_FOUND to Res.string.msg_conn_host_not_found,
        ConnectionErrorMessages.CONNECTION_REFUSED to Res.string.msg_conn_refused,
        ConnectionErrorMessages.MAC_SCREEN_SHARING_OFF to Res.string.msg_conn_mac_screen_sharing_off,
        ConnectionErrorMessages.VNC_REFUSED to Res.string.msg_conn_vnc_refused,
        ConnectionErrorMessages.AUTH_FAILED to Res.string.msg_conn_auth_failed,
        ConnectionErrorMessages.PAIRING_REQUIRED to Res.string.msg_conn_pairing_required,
        ConnectionErrorMessages.NETWORK_TIMEOUT to Res.string.msg_conn_network_timeout,
        ConnectionErrorMessages.RELAY_ERROR to Res.string.msg_conn_relay_error,
        ConnectionErrorMessages.GENERIC to Res.string.msg_conn_generic,
        ConnectionErrorMessages.NEGOTIATION to Res.string.msg_conn_negotiation,
        ConnectionErrorMessages.FINGERPRINT_MISMATCH to Res.string.msg_conn_fingerprint_mismatch,
        ConnectionErrorMessages.INTERRUPTED to Res.string.msg_conn_interrupted,
        ConnectionErrorMessages.INTERRUPTED_CHECK to Res.string.msg_conn_interrupted_check,
        NOT_PAIRED_MESSAGE to Res.string.msg_conn_not_paired,
    )
}

/**
 * The UI-boundary mapping for a connection failure: Lumina's own messages become
 * their string resource; anything else is detail the engine or route resolver
 * produced about this specific failure, shown as it came.
 */
internal fun connectionErrorText(message: String): UiText = connectionErrorTexts[message]?.let { uiText(it) } ?: verbatim(message)

/** What the connect dialog shows for a Lumina computer that hasn't paired with this device. */
internal val NOT_PAIRED_TEXT: UiText get() = connectionErrorText(NOT_PAIRED_MESSAGE)
