package com.lumina.engine.rust

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RustBridgeErrorMappingTest {
    @Test
    fun humanizeFfiFailure_maps_common_cases() {
        assertEquals(
            "Host certificate is not trusted",
            RustBridgeErrorMapping.humanizeFfiFailure("cert trust failed"),
        )
        assertEquals("Connection timed out", RustBridgeErrorMapping.humanizeFfiFailure("timeout waiting"))
        assertEquals("Rust engine error", RustBridgeErrorMapping.humanizeFfiFailure(null))
    }

    @Test
    fun classify_prefers_typed_codes_over_message_text() {
        assertEquals(
            ConnectionFailureKind.Auth,
            RustBridgeErrorMapping.classify(FfiException("handshake rejected by host", code = "AuthFailed")),
        )
        assertEquals(ConnectionFailureKind.Timeout, RustBridgeErrorMapping.classify(FfiException("operation aborted", code = "Timeout")))
        assertEquals(ConnectionFailureKind.Transient, RustBridgeErrorMapping.classify(FfiException("Transport error", code = "Transport")))
        assertEquals(
            ConnectionFailureKind.Negotiation("host selected H264, but this viewer cannot decode it"),
            RustBridgeErrorMapping.classify(
                FfiException("host selected H264, but this viewer cannot decode it", code = "NegotiationFailed"),
            ),
        )
        // Codes without classification semantics (Rust's coarse ConnectionFailed
        // bucket, iOS NSError domains) fall back to the message keywords.
        assertEquals(
            ConnectionFailureKind.Transient,
            RustBridgeErrorMapping.classify(FfiException("connection failed", code = "ConnectionFailed")),
        )
    }

    @Test
    fun classify_maps_message_keywords_once() {
        val cases =
            mapOf(
                "VNC authentication failed" to ConnectionFailureKind.Auth,
                "wrong password for host" to ConnectionFailureKind.Auth,
                "unauthorized viewer" to ConnectionFailureKind.Auth,
                "relay fetch failed: 502" to ConnectionFailureKind.Relay,
                "certificate trust failed for host 10.0.0.8" to ConnectionFailureKind.Unsupported,
                "connect timeout waiting for hello" to ConnectionFailureKind.Timeout,
                "request deadline exceeded" to ConnectionFailureKind.Timeout,
                "connection refused by 192.168.0.4:5900" to ConnectionFailureKind.Refused,
                "connection reset by peer" to ConnectionFailureKind.Refused,
                "no such host: office-desktop" to ConnectionFailureKind.HostNotFound,
                "unable to resolve address" to ConnectionFailureKind.HostNotFound,
                "host unreachable" to ConnectionFailureKind.Unreachable,
                "network is offline" to ConnectionFailureKind.Transient,
                "link reset" to ConnectionFailureKind.Transient,
                "permission denied" to ConnectionFailureKind.Unknown("permission denied"),
            )
        cases.forEach { (message, expected) ->
            assertEquals(expected, RustBridgeErrorMapping.classify(message), "classifying \"$message\"")
        }
    }

    @Test
    fun classify_auth_outranks_transport_keywords() {
        // The fix for an auth failure is the password; it must never be treated
        // as a reconnectable transport blip even when the text mentions both.
        assertEquals(
            ConnectionFailureKind.Auth,
            RustBridgeErrorMapping.classify("authentication failed while opening connection"),
        )
        assertFalse(RustBridgeErrorMapping.isReconnectableFailure("authentication failed while opening connection"))
    }

    @Test
    fun isReconnectableFailure_detects_transient_errors() {
        assertTrue(RustBridgeErrorMapping.isReconnectableFailure("connection reset by peer"))
        assertFalse(RustBridgeErrorMapping.isReconnectableFailure("invalid password"))
    }
}
