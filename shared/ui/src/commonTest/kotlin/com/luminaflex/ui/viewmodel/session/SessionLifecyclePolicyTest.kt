package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.engine.rust.RustBridgeErrorMapping
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
    fun autoReconnect_requires_config_and_transient_error() {
        val enabled = LuminaConfig().copy(app = LuminaConfig().app.copy(autoReconnectSessions = true))
        val disabled = LuminaConfig().copy(app = LuminaConfig().app.copy(autoReconnectSessions = false))

        assertTrue(SessionLifecyclePolicy.shouldAutoReconnect(enabled, "connection reset by peer"))
        assertTrue(SessionLifecyclePolicy.shouldAutoReconnect(enabled, "network timeout"))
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
        assertTrue(msg.contains("1 of ${SessionLifecyclePolicy.MAX_AUTO_RECONNECT_ATTEMPTS}"))
        assertTrue(msg.contains("2s"))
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
    fun reconnectableFailure_matches_coordinator_transient_set() {
        assertTrue(RustBridgeErrorMapping.isReconnectableFailure("offline"))
        assertTrue(RustBridgeErrorMapping.isReconnectableFailure("host unreachable"))
        assertFalse(RustBridgeErrorMapping.isReconnectableFailure("permission denied"))
    }

    @Test
    fun recordingToast_messages_cover_start_stop_export() {
        assertEquals(
            "Recording started",
            SessionLifecyclePolicy.recordingToastMessage(partialRecording = false, starting = true),
        )
        assertEquals(
            "Recording started (video only)",
            SessionLifecyclePolicy.recordingToastMessage(partialRecording = true, starting = true),
        )
        assertEquals(
            "Recording exported to /tmp/out.mp4",
            SessionLifecyclePolicy.recordingToastMessage(
                partialRecording = false,
                starting = false,
                exportedPath = "/tmp/out.mp4",
            ),
        )
        assertEquals(
            "Recording saved to /tmp/raw.lrec",
            SessionLifecyclePolicy.recordingToastMessage(
                partialRecording = false,
                starting = false,
                path = "/tmp/raw.lrec",
            ),
        )
        assertEquals(
            "Recording stopped",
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
}
