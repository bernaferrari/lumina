package com.lumina.engine.rust

import com.lumina.domain.connectivity.ConnectionRetryHint

/**
 * The single classification of a connection/engine failure.
 *
 * Produced only by [RustBridgeErrorMapping.classify]; every layer (reconnect policy,
 * humanized engine copy, session UI messages) branches on this type instead of
 * re-sniffing error strings.
 */
sealed interface ConnectionFailureKind {
    /** Credential rejection — the fix is the right password, not the network. */
    data object Auth : ConnectionFailureKind

    /** Relay / signaling server failed (relay errors and 5xx gateway statuses). */
    data object Relay : ConnectionFailureKind

    /** Host identity or capability the client refuses to accept (untrusted certificate). */
    data object Unsupported : ConnectionFailureKind

    /** Host and viewer disagree on the handshake or media settings. */
    data class Negotiation(val message: String) : ConnectionFailureKind

    /** Connection or bounded wait deadline elapsed. */
    data object Timeout : ConnectionFailureKind

    /** Peer actively refused or reset the connection. */
    data object Refused : ConnectionFailureKind

    /** Name resolution failed — the address does not resolve to a host. */
    data object HostNotFound : ConnectionFailureKind

    /** No route to the host right now. */
    data object Unreachable : ConnectionFailureKind

    /** Generic transport blip that may recover on retry (link drop, offline, ...). */
    data object Transient : ConnectionFailureKind

    /** Anything else; [message] is carried for logging only, never re-sniffed. */
    data class Unknown(val message: String?) : ConnectionFailureKind
}

/**
 * Shared FFI error/message helpers used by JVM and iOS [RustEngineBridge] implementations
 * to reduce platform drift at the UniFFI boundary.
 *
 * This object is the ONLY keyword sniffer in the codebase: failures are classified once,
 * here, from the typed [FfiException.code] when it carries semantics, with message-keyword
 * matching as the documented last-resort fallback (iOS NSError domains and plain transport
 * exceptions have no meaningful code, and Rust's coarse `ConnectionFailed` bucket hides the
 * real cause in the message). Callers translate [ConnectionFailureKind] into policy or copy;
 * they never match on error text themselves.
 */
object RustBridgeErrorMapping {
    /** Typed codes that always classify without looking at the message. */
    private const val CODE_AUTH_FAILED = "AuthFailed"
    private const val CODE_TIMEOUT = "Timeout"
    private const val CODE_TRANSPORT = "Transport"
    private const val CODE_NEGOTIATION_FAILED = "NegotiationFailed"

    fun classify(error: Throwable): ConnectionFailureKind = classify(error.message, (error as? FfiException)?.code)

    fun classify(message: String?, code: String? = null): ConnectionFailureKind {
        when (code) {
            CODE_AUTH_FAILED -> return ConnectionFailureKind.Auth
            CODE_TIMEOUT -> return ConnectionFailureKind.Timeout
            CODE_TRANSPORT -> return ConnectionFailureKind.Transient
            CODE_NEGOTIATION_FAILED -> return ConnectionFailureKind.Negotiation(message?.trim().orEmpty())
        }
        val m = message?.lowercase().orEmpty()
        return when {
            // Auth first: credential failures read like "couldn't connect" but the
            // fix is the password, not the network.
            containsAny(
                m,
                "auth", "password", "credential", "unauthorized", "forbidden",
                "signed out", "not signed in", "isn't signed in", "isn’t signed in",
                "sign-in required", "sign in required", "switch to the right tailnet",
            ) ->
                ConnectionFailureKind.Auth
            containsAny(m, "relay", "502", "503", "504") ->
                ConnectionFailureKind.Relay
            containsAny(m, "timeout", "timed out", "deadline", "expired") ->
                ConnectionFailureKind.Timeout
            containsAny(m, "refused", "reset by peer", "connection reset") ->
                ConnectionFailureKind.Refused
            containsAny(m, "not found", "no such host", "unknown host", "name resolution", "unable to resolve") ->
                ConnectionFailureKind.HostNotFound
            m.contains("unreachable") ->
                ConnectionFailureKind.Unreachable
            containsAny(m, "connection", "network", "offline", "reset") ->
                ConnectionFailureKind.Transient
            // Untrusted-host identity sorts last so mixed texts keep the transport
            // classification the session UI has always shown.
            m.contains("cert") && m.contains("trust") ->
                ConnectionFailureKind.Unsupported
            else ->
                ConnectionFailureKind.Unknown(message?.trim())
        }
    }

    fun humanizeFfiFailure(message: String?, fallback: String = "Rust engine error"): String {
        val m = message?.trim().orEmpty()
        if (m.isEmpty()) return fallback
        return when (classify(message)) {
            ConnectionFailureKind.Unsupported -> "Host certificate is not trusted"
            is ConnectionFailureKind.Negotiation -> m
            ConnectionFailureKind.Timeout -> "Connection timed out"
            ConnectionFailureKind.Refused -> "Connection refused"
            ConnectionFailureKind.Unreachable -> "Host unreachable"
            else -> m
        }
    }

    fun isReconnectableFailure(message: String?): Boolean = isReconnectable(classify(message))

    /** Preserve typed error semantics before user-facing copy is substituted. */
    fun isReconnectableFailure(error: Throwable): Boolean = (error as? ConnectionRetryHint)?.retryable ?: isReconnectable(classify(error))

    private fun isReconnectable(failure: ConnectionFailureKind): Boolean = when (failure) {
        ConnectionFailureKind.Timeout,
        ConnectionFailureKind.Refused,
        ConnectionFailureKind.Unreachable,
        ConnectionFailureKind.Transient,
        -> true
        else -> false
    }

    private fun containsAny(value: String, vararg terms: String): Boolean = terms.any(value::contains)
}
