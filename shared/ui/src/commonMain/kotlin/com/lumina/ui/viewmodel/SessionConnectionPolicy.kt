package com.lumina.ui.viewmodel

import com.lumina.connectivity.resolver.RouteResolutionException
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping

/**
 * User-friendly connection-failure copy. Classification itself lives in the engine's
 * single sniffer ([RustBridgeErrorMapping.classify]); this only maps the resulting
 * [ConnectionFailureKind] to the actionable messages surfaced via
 * [SessionUiState.errorMessage].
 */
internal fun classifyConnectionError(error: Throwable, transport: TransportType? = null): String {
    if (error is com.lumina.engine.runtime.RuntimeIdentityGateException) return ConnectionErrorMessages.APP_UPDATE_REQUIRED
    (error as? RouteResolutionException)?.detail?.let { return it }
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
        ConnectionFailureKind.Refused -> ConnectionErrorMessages.CONNECTION_REFUSED
        ConnectionFailureKind.HostNotFound -> ConnectionErrorMessages.HOST_NOT_FOUND
        is ConnectionFailureKind.Negotiation -> (error as? com.lumina.engine.rust.FfiException)?.message
            ?.takeIf(String::isNotBlank) ?: "Video settings are incompatible. Update the host and try again."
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
    const val CONNECTION_REFUSED = "Connection refused — is Lumina running on the remote computer?"
    const val AUTH_FAILED = "Authentication failed — check your password"
    const val PAIRING_REQUIRED = "This device no longer has access. Pair it again from Lumina on the other computer."
    const val NETWORK_TIMEOUT = "Network timeout — check your internet connection"
    const val RELAY_ERROR = "Couldn’t reach the connection server. It may be down; try again in a moment."
    const val GENERIC = "Couldn’t connect. Check that the other device is online."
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
