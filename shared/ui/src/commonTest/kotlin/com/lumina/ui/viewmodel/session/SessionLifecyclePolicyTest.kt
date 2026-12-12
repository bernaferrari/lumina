package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.relay.RelayAuthException
import com.lumina.connectivity.relay.RelayConnectivityException
import com.lumina.connectivity.relay.RelayServerException
import com.lumina.domain.model.AppSettings
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.TransportType
import com.lumina.engine.rust.FfiException
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_reconnecting_try_of_in_s
import com.lumina.ui.res.msg_recording_exported_to
import com.lumina.ui.res.msg_recording_saved_to
import com.lumina.ui.res.msg_recording_started
import com.lumina.ui.res.msg_recording_started_video_only
import com.lumina.ui.res.msg_recording_stopped
import com.lumina.ui.text.assertText
import com.lumina.ui.viewmodel.classifyConnectionError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Session lifecycle characterization: reconnect policy, error humanization, input math edges.
 *
 * These lock the contracts between SessionViewModel and its coordinators/services by
 * exercising the REAL pure helpers — [SessionLifecyclePolicy], [SessionInputMath],
 * [RustBridgeErrorMapping] — rather than re-implementing them. Any drift in the
 * coordinator delegation surfaces here instead of passing silently.
 */
class SessionLifecyclePolicyTest {
    @Test
    fun typedRelayOutageKeepsReconnectChainAliveWhileDenialStopsIt() {
        assertNotNull(
            SessionLifecyclePolicy.reconnectReason(
                RelayConnectivityException("Relay timed out during connect"),
                "Connection server unavailable",
            ),
        )
        assertNotNull(
            SessionLifecyclePolicy.reconnectReason(
                RelayServerException("Relay unavailable", statusCode = 503),
                "Connection server unavailable",
            ),
        )
        assertNull(
            SessionLifecyclePolicy.reconnectReason(
                RelayAuthException("Relay rejected credentials"),
                "Connection failed",
            ),
        )
    }

    @Test
    fun runtimeMismatchPreservesTheLocalRepairActionWithoutNetworkRetries() {
        val error = kotlin.test.assertFailsWith<com.lumina.engine.runtime.RuntimeIdentityGateException> {
            com.lumina.engine.runtime.RuntimeIdentityGate.initialize(
                provider = { com.lumina.engine.runtime.RuntimeIdentity("expected", "0.1.0", "uniffi-0.32") },
                nativeIdentity = {
                    com.lumina.engine.runtime.RuntimeIdentityContract.encode(
                        com.lumina.engine.runtime.RuntimeIdentity("stale", "0.1.0", "uniffi-0.32"),
                    )
                },
                initializeNative = { error("Mismatched runtime must never initialize") },
            )
        }
        val message = classifyConnectionError(error, TransportType.QUIC)
        assertEquals(error.message, message)
        assertTrue("different source revision" in message)
        assertTrue("Update the app and native runtime" in message)
        assertNull(SessionLifecyclePolicy.reconnectReason(error, message))
    }

    @Test
    fun autoReconnect_requires_config_and_transient_error() {
        val enabled = LuminaConfig().copy(app = LuminaConfig().app.copy(autoReconnectSessions = true))
        val disabled = LuminaConfig().copy(app = LuminaConfig().app.copy(autoReconnectSessions = false))

        assertTrue(SessionLifecyclePolicy.shouldAutoReconnect(enabled, "connection reset by peer"))
        assertTrue(SessionLifecyclePolicy.shouldAutoReconnect(enabled, "network timeout"))
        assertTrue(SessionLifecyclePolicy.shouldAutoReconnect(enabled, "companion request timed out: timed out waiting on channel"))
        assertFalse(SessionLifecyclePolicy.shouldAutoReconnect(enabled, "invalid password"))
        assertFalse(SessionLifecyclePolicy.shouldAutoReconnect(disabled, "connection reset by peer"))
    }

    @Test
    fun reconnectDelay_backs_off_then_exhausts() {
        assertEquals(2_000L, SessionLifecyclePolicy.nextReconnectDelayMs(0))
        assertEquals(4_000L, SessionLifecyclePolicy.nextReconnectDelayMs(1))
        assertEquals(8_000L, SessionLifecyclePolicy.nextReconnectDelayMs(2))
        assertEquals(16_000L, SessionLifecyclePolicy.nextReconnectDelayMs(3))
        assertEquals(30_000L, SessionLifecyclePolicy.nextReconnectDelayMs(4))
        assertEquals(null, SessionLifecyclePolicy.nextReconnectDelayMs(5))
        assertEquals(null, SessionLifecyclePolicy.nextReconnectDelayMs(-1))
    }

    @Test
    fun reconnectingStatusMessage_includes_attempt_budget() {
        val msg = SessionLifecyclePolicy.reconnectingStatusMessage(0, 2_000L)
        assertText(Res.string.msg_reconnecting_try_of_in_s, msg, 1, SessionLifecyclePolicy.MAX_AUTO_RECONNECT_ATTEMPTS, 2)
    }

    @Test
    fun humanizeEngineError_surfaces_actionable_copy() {
        assertEquals(
            "Host certificate is not trusted",
            RustBridgeErrorMapping.humanizeFfiFailure("cert trust failed"),
        )
        assertEquals("Connection timed out", RustBridgeErrorMapping.humanizeFfiFailure("timeout waiting"))
        assertEquals("Rust engine error", RustBridgeErrorMapping.humanizeFfiFailure(null))
        assertEquals("Connection refused", RustBridgeErrorMapping.humanizeFfiFailure("connection refused"))
    }

    @Test
    fun nativeCodecMismatchShowsTheHostUpgradeAction() {
        val detail = "host does not report its video codec; update the host"
        assertEquals(detail, classifyConnectionError(FfiException(detail, code = "NegotiationFailed")))
    }

    @Test
    fun incompatibleHandshakeShowsUpdateGuidanceWithoutRetryingOrPairingAgain() {
        val detail = "Update Lumina on both devices to establish this secure connection."
        val error = FfiException(detail, code = "NegotiationFailed")
        for (transport in listOf(TransportType.QUIC, TransportType.WEBRTC)) {
            val message = classifyConnectionError(error, transport)
            assertEquals(detail, message)
            assertNull(SessionLifecyclePolicy.reconnectReason(error, message))
        }
    }

    @Test
    fun rejectedNativePairingExplainsHowToRestoreAccessWithoutRetrying() {
        val error = FfiException("authentication failed", code = "AuthFailed")
        val message = classifyConnectionError(error, TransportType.QUIC)

        assertEquals(
            "This computer doesn’t accept this device’s pairing. A new pairing link expires if it isn’t used within 10 minutes. Pair again from Lumina on that computer.",
            message,
        )
        assertNull(SessionLifecyclePolicy.reconnectReason(error, message))
    }

    @Test
    fun aRefusedScreenSharingConnectionSaysHowToTurnItOn() {
        val refused = IllegalStateException("Connection refused (os error 61)")
        val mac = classifyConnectionError(refused, vnc = true, mac = true)
        assertTrue("System Settings › General › Sharing" in mac, mac)
        assertTrue("VNC server" in classifyConnectionError(refused, vnc = true), "Other VNC computers")
        assertTrue("Lumina" in classifyConnectionError(refused), "A Lumina computer keeps its own advice")
        // Nothing to retry until someone turns it on.
        assertNull(SessionLifecyclePolicy.reconnectReason(refused, mac))
    }

    @Test
    fun bridgeAuthenticationStillAsksForThePassword() {
        val error = FfiException("authentication failed", code = "AuthFailed")
        for (transport in listOf(TransportType.VNC, TransportType.RDP)) {
            assertEquals("Authentication failed — check your password", classifyConnectionError(error, transport))
        }
    }

    @Test
    fun nativeTransportInterruptionStillAllowsReconnect() {
        val error = FfiException("connection failed", code = "ConnectionFailed")
        val message = classifyConnectionError(error, TransportType.QUIC)

        assertEquals("Couldn’t connect. Check that the other device is online.", message)
        assertTrue(SessionLifecyclePolicy.reconnectReason(error, message) != null)
    }

    @Test
    fun reconnectableFailure_matches_coordinator_transient_set() {
        assertTrue(RustBridgeErrorMapping.isReconnectableFailure("offline"))
        assertTrue(RustBridgeErrorMapping.isReconnectableFailure("host unreachable"))
        assertFalse(RustBridgeErrorMapping.isReconnectableFailure("permission denied"))
    }

    @Test
    fun recordingToast_messages_cover_start_stop_export() {
        assertText(
            Res.string.msg_recording_started,
            SessionLifecyclePolicy.recordingToastMessage(partialRecording = false, starting = true),
        )
        assertText(
            Res.string.msg_recording_started_video_only,
            SessionLifecyclePolicy.recordingToastMessage(partialRecording = true, starting = true),
        )
        assertText(
            Res.string.msg_recording_exported_to,
            SessionLifecyclePolicy.recordingToastMessage(
                partialRecording = false,
                starting = false,
                exportedPath = "/tmp/out.mp4",
            ),
            "/tmp/out.mp4",
        )
        assertText(
            Res.string.msg_recording_saved_to,
            SessionLifecyclePolicy.recordingToastMessage(
                partialRecording = false,
                starting = false,
                path = "/tmp/raw.lrec",
            ),
            "/tmp/raw.lrec",
        )
        assertText(
            Res.string.msg_recording_stopped,
            SessionLifecyclePolicy.recordingToastMessage(partialRecording = false, starting = false),
        )
    }

    @Test
    fun inputMath_center_tap_and_trackpad_drag_are_stable() {
        val mid = SessionInputMath.normalizedToFrame(0.5f, 0.5f, 1920, 1080)
        assertEquals(960, mid!!.x)
        assertEquals(540, mid.y)

        val drag =
            SessionInputMath.trackpadDrag(
                cursorX = 0.5f,
                cursorY = 0.5f,
                deltaX = 0f,
                deltaY = 0f,
                canvasWidth = 1920f,
                canvasHeight = 1080f,
                frameWidth = 1920,
                frameHeight = 1080,
            )
        // zero delta should not produce a move
        assertEquals(null, drag)
    }

    @Test
    fun relayPassword_required_when_blank() {
        assertTrue(SessionLifecyclePolicy.requiresRelayPassword(null))
        assertTrue(SessionLifecyclePolicy.requiresRelayPassword(""))
        assertTrue(SessionLifecyclePolicy.requiresRelayPassword("   "))
        assertFalse(SessionLifecyclePolicy.requiresRelayPassword("s3cret"))
    }

    @Test
    fun certTrustDecision_covers_prompt_match_and_mismatch() {
        assertEquals(
            CertTrustDecision.NEEDS_PROMPT,
            SessionLifecyclePolicy.certTrustDecision("host", "abc", emptyMap()),
        )
        assertEquals(
            CertTrustDecision.TRUSTED,
            SessionLifecyclePolicy.certTrustDecision(
                "host",
                "AA:BB",
                mapOf("host" to "aa:bb"),
            ),
        )
        assertEquals(
            CertTrustDecision.MISMATCH,
            SessionLifecyclePolicy.certTrustDecision(
                "host",
                "deadbeef",
                mapOf("host" to "cafebabe"),
            ),
        )
    }

    @Test
    fun autoReconnectDecision_waits_while_budget_remains() {
        val config = LuminaConfig()
        assertEquals(
            AutoReconnectDecision.WAIT,
            SessionLifecyclePolicy.autoReconnectDecision(
                attemptIndex = 0,
                config = config,
                message = "connection reset by peer",
                currentStatus = ConnectionStatus.RECONNECTING,
            ),
        )
        // Last in-budget attempt (index 4) still waits.
        assertEquals(
            AutoReconnectDecision.WAIT,
            SessionLifecyclePolicy.autoReconnectDecision(4, config, "timeout", ConnectionStatus.RECONNECTING),
        )
    }

    @Test
    fun autoReconnectDecision_exhausts_after_max_attempts() {
        assertEquals(
            AutoReconnectDecision.EXHAUSTED,
            SessionLifecyclePolicy.autoReconnectDecision(
                SessionLifecyclePolicy.MAX_AUTO_RECONNECT_ATTEMPTS,
                LuminaConfig(),
                "connection reset by peer",
                ConnectionStatus.RECONNECTING,
            ),
        )
    }

    @Test
    fun autoReconnectDecision_skips_when_disabled_or_non_transient() {
        val disabled = LuminaConfig(app = AppSettings(autoReconnectSessions = false))
        assertEquals(
            AutoReconnectDecision.SKIP,
            SessionLifecyclePolicy.autoReconnectDecision(
                0,
                disabled,
                "connection reset by peer",
                ConnectionStatus.RECONNECTING,
            ),
        )
        // Fatal failures (e.g. auth) never auto-reconnect even when enabled.
        assertEquals(
            AutoReconnectDecision.SKIP,
            SessionLifecyclePolicy.autoReconnectDecision(
                0,
                LuminaConfig(),
                "invalid password",
                ConnectionStatus.RECONNECTING,
            ),
        )
    }

    @Test
    fun autoReconnectDecision_skips_when_user_cancelled_during_wait() {
        // The user disconnected while the reconnect delay was elapsing — bail out
        // regardless of remaining budget.
        assertEquals(
            AutoReconnectDecision.SKIP,
            SessionLifecyclePolicy.autoReconnectDecision(
                1,
                LuminaConfig(),
                "connection reset by peer",
                ConnectionStatus.DISCONNECTED,
            ),
        )
        assertEquals(
            AutoReconnectDecision.SKIP,
            SessionLifecyclePolicy.autoReconnectDecision(
                1,
                LuminaConfig(),
                "connection reset by peer",
                ConnectionStatus.CONNECTED,
            ),
        )
    }
}
