package com.lumina.engine.sunshine

import com.lumina.engine.rust.FfiException
import kotlinx.coroutines.TimeoutCancellationException

/** The stable, coarse area in which a session failure occurred. */
enum class SunshineSessionDiagnosticCategory(val wireName: String) {
    ROUTE("route"),
    IDENTITY("identity"),
    PERMISSION("permission"),
    DECODER("decoder"),
    TIMEOUT("timeout"),
    HOST_BUSY("host_busy"),
    INPUT("input"),
    CAPABILITY("capability"),
    UNKNOWN("unknown"),
}

/** The stage of a Sunshine operation used to disambiguate otherwise generic platform errors. */
enum class SunshineFailureContext {
    CONNECTION,
    STREAM,
    INPUT,
}

/** Explicit actions that a client can offer after a session failure. */
enum class SunshineSessionRecoveryAction(val wireName: String) {
    NONE("none"),
    RETRY("retry"),
    REPAIR_PAIRING("repair_pairing"),
    GRANT_PERMISSION("grant_permission"),
    RECONNECT("reconnect"),
}

/** The recovery affordance represented by the current session state. */
enum class SunshineSessionRecoveryState(val wireName: String) {
    NONE("none"),
    RETRY_AVAILABLE("retry_available"),
    PAIRING_REQUIRED("pairing_required"),
    PERMISSION_REQUIRED("permission_required"),
    RECONNECT_REQUIRED("reconnect_required"),
}

/** Stable machine-readable failure identifiers. User-visible text is deliberately fixed below. */
enum class SunshineSessionDiagnosticCode(
    val wireName: String,
    val category: SunshineSessionDiagnosticCategory,
    val recoveryAction: SunshineSessionRecoveryAction,
    val recoveryState: SunshineSessionRecoveryState,
    val userMessage: String,
) {
    ROUTE_UNREACHABLE(
        wireName = "route_unreachable",
        category = SunshineSessionDiagnosticCategory.ROUTE,
        recoveryAction = SunshineSessionRecoveryAction.RECONNECT,
        recoveryState = SunshineSessionRecoveryState.RECONNECT_REQUIRED,
        userMessage = "The computer cannot be reached right now.",
    ),
    ROUTE_REFUSED(
        wireName = "route_refused",
        category = SunshineSessionDiagnosticCategory.ROUTE,
        recoveryAction = SunshineSessionRecoveryAction.RETRY,
        recoveryState = SunshineSessionRecoveryState.RETRY_AVAILABLE,
        userMessage = "The computer refused the connection.",
    ),
    ROUTE_FAILURE(
        wireName = "route_failure",
        category = SunshineSessionDiagnosticCategory.ROUTE,
        recoveryAction = SunshineSessionRecoveryAction.RETRY,
        recoveryState = SunshineSessionRecoveryState.RETRY_AVAILABLE,
        userMessage = "The computer could not be reached. Check the connection and retry.",
    ),
    IDENTITY_UNTRUSTED(
        wireName = "identity_untrusted",
        category = SunshineSessionDiagnosticCategory.IDENTITY,
        recoveryAction = SunshineSessionRecoveryAction.REPAIR_PAIRING,
        recoveryState = SunshineSessionRecoveryState.PAIRING_REQUIRED,
        userMessage = "The computer's identity could not be verified. Pair it again.",
    ),
    IDENTITY_INVALID(
        wireName = "identity_invalid",
        category = SunshineSessionDiagnosticCategory.IDENTITY,
        recoveryAction = SunshineSessionRecoveryAction.REPAIR_PAIRING,
        recoveryState = SunshineSessionRecoveryState.PAIRING_REQUIRED,
        userMessage = "The saved pairing is no longer valid. Pair the computer again.",
    ),
    PERMISSION_REQUIRED(
        wireName = "permission_required",
        category = SunshineSessionDiagnosticCategory.PERMISSION,
        recoveryAction = SunshineSessionRecoveryAction.GRANT_PERMISSION,
        recoveryState = SunshineSessionRecoveryState.PERMISSION_REQUIRED,
        userMessage = "Permission is required to use this session.",
    ),
    DECODER_UNSUPPORTED(
        wireName = "decoder_unsupported",
        category = SunshineSessionDiagnosticCategory.DECODER,
        recoveryAction = SunshineSessionRecoveryAction.RETRY,
        recoveryState = SunshineSessionRecoveryState.RETRY_AVAILABLE,
        userMessage = "This device cannot decode the selected video format. Choose another format and retry.",
    ),
    DECODER_FAILURE(
        wireName = "decoder_failure",
        category = SunshineSessionDiagnosticCategory.DECODER,
        recoveryAction = SunshineSessionRecoveryAction.RETRY,
        recoveryState = SunshineSessionRecoveryState.RETRY_AVAILABLE,
        userMessage = "Video decoding stopped. Retry the session.",
    ),
    TIMEOUT(
        wireName = "timeout",
        category = SunshineSessionDiagnosticCategory.TIMEOUT,
        recoveryAction = SunshineSessionRecoveryAction.RETRY,
        recoveryState = SunshineSessionRecoveryState.RETRY_AVAILABLE,
        userMessage = "The session timed out. Retry the connection.",
    ),
    VIDEO_STALLED(
        wireName = "video_stalled",
        category = SunshineSessionDiagnosticCategory.TIMEOUT,
        recoveryAction = SunshineSessionRecoveryAction.RETRY,
        recoveryState = SunshineSessionRecoveryState.RETRY_AVAILABLE,
        userMessage = "Video stopped arriving. Check the computer's connection and retry.",
    ),
    HOST_BUSY(
        wireName = "host_busy",
        category = SunshineSessionDiagnosticCategory.HOST_BUSY,
        recoveryAction = SunshineSessionRecoveryAction.RECONNECT,
        recoveryState = SunshineSessionRecoveryState.RECONNECT_REQUIRED,
        userMessage = "Sunshine has an active session that could not be resumed.",
    ),
    INPUT_FAILURE(
        wireName = "input_failure",
        category = SunshineSessionDiagnosticCategory.INPUT,
        recoveryAction = SunshineSessionRecoveryAction.RECONNECT,
        recoveryState = SunshineSessionRecoveryState.RECONNECT_REQUIRED,
        userMessage = "Remote input stopped. Reconnect to try again.",
    ),
    UNSUPPORTED_CAPABILITY(
        wireName = "unsupported_capability",
        category = SunshineSessionDiagnosticCategory.CAPABILITY,
        recoveryAction = SunshineSessionRecoveryAction.NONE,
        recoveryState = SunshineSessionRecoveryState.NONE,
        userMessage = "Sunshine playback is unavailable on this platform.",
    ),
    UNKNOWN(
        wireName = "unknown",
        category = SunshineSessionDiagnosticCategory.UNKNOWN,
        recoveryAction = SunshineSessionRecoveryAction.RETRY,
        recoveryState = SunshineSessionRecoveryState.RETRY_AVAILABLE,
        userMessage = "The Sunshine session stopped. Retry the connection.",
    ),
}

/**
 * A safe session failure value. It intentionally contains no exception, endpoint, credential,
 * or backend payload; callers can safely retain it in observable UI state.
 */
data class SunshineSessionDiagnostic(val code: SunshineSessionDiagnosticCode) {
    val category: SunshineSessionDiagnosticCategory get() = code.category
    val userMessage: String get() = code.userMessage
    val recoveryAction: SunshineSessionRecoveryAction get() = code.recoveryAction
    val recoveryState: SunshineSessionRecoveryState get() = code.recoveryState
}

/** An explicitly classified failure that a platform backend can raise without exposing details. */
class SunshineSessionFailure(val diagnosticCode: SunshineSessionDiagnosticCode) : Exception()

/**
 * Maps platform/backend failures to a stable, redacted diagnostic.
 *
 * The exception text is used only as a private classification hint. It is never copied into the
 * returned diagnostic, its user message, or the stream state.
 */
fun sunshineSessionDiagnostic(
    error: Throwable,
    context: SunshineFailureContext = SunshineFailureContext.CONNECTION,
): SunshineSessionDiagnostic {
    if (error is SunshineSessionFailure) return SunshineSessionDiagnostic(error.diagnosticCode)
    if (error is FfiException && error.code == "LuminaSunshine.VideoStalled") {
        return SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.VIDEO_STALLED)
    }
    if (error is SunshineUnsupportedCapabilityException) {
        return SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.UNSUPPORTED_CAPABILITY)
    }
    if (error is SunshineHostBusyException) return SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.HOST_BUSY)
    if (error is TimeoutCancellationException) return SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.TIMEOUT)

    val hint = buildString {
        append(error.message.orEmpty())
        if (error is FfiException) append(' ').append(error.code.orEmpty())
    }.lowercase()

    val code = when {
        containsAny(hint, "timeout", "timed out", "deadline exceeded", "no video frames", "no frames", "stalled") ->
            SunshineSessionDiagnosticCode.TIMEOUT
        containsAny(hint, "permission denied", "permission required", "not permitted", "forbidden", "access denied") ->
            SunshineSessionDiagnosticCode.PERMISSION_REQUIRED
        containsAny(hint, "certificate", "cert trust", "untrusted", "trust failed") ->
            SunshineSessionDiagnosticCode.IDENTITY_UNTRUSTED
        containsAny(hint, "identity", "credential", "pairing", "authentication", "auth failed") ->
            SunshineSessionDiagnosticCode.IDENTITY_INVALID
        containsAny(hint, "decoder unsupported", "unsupported codec", "no decoder", "cannot decode") ->
            SunshineSessionDiagnosticCode.DECODER_UNSUPPORTED
        context == SunshineFailureContext.STREAM &&
            containsAny(hint, "decoder", "decode", "codec", "media", "present", "frame") ->
            SunshineSessionDiagnosticCode.DECODER_FAILURE
        context == SunshineFailureContext.INPUT ||
            containsAny(hint, "input", "mouse", "keyboard", "key event", "button event") ->
            SunshineSessionDiagnosticCode.INPUT_FAILURE
        containsAny(hint, "refused", "connection refused") ->
            SunshineSessionDiagnosticCode.ROUTE_REFUSED
        containsAny(hint, "unreachable", "no route", "network", "offline", "unknown host", "host not found") ->
            SunshineSessionDiagnosticCode.ROUTE_UNREACHABLE
        context == SunshineFailureContext.CONNECTION &&
            containsAny(hint, "connect", "socket", "route", "host") ->
            SunshineSessionDiagnosticCode.ROUTE_FAILURE
        else -> SunshineSessionDiagnosticCode.UNKNOWN
    }
    return SunshineSessionDiagnostic(code)
}

private fun containsAny(value: String, vararg terms: String): Boolean = terms.any(value::contains)
