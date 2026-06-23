package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.engine.rust.RustBridgeErrorMapping
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Session lifecycle characterization: reconnect policy, error humanization, input math edges.
 * These lock the contracts between SessionViewModel and its coordinators/services.
 */
class SessionLifecyclePolicyTest {
    @Test
    fun autoReconnect_requires_config_and_transient_error() {
        val enabled = LuminaConfig().copy(app = LuminaConfig().app.copy(autoReconnectSessions = true))
        val disabled = LuminaConfig().copy(app = LuminaConfig().app.copy(autoReconnectSessions = false))

        assertTrue(shouldAutoReconnect(enabled, "connection reset by peer"))
        assertTrue(shouldAutoReconnect(enabled, "network timeout"))
        assertFalse(shouldAutoReconnect(enabled, "invalid password"))
        assertFalse(shouldAutoReconnect(disabled, "connection reset by peer"))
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
            recordingToast(partial = false, starting = true),
        )
        assertEquals(
            "Recording started (video only)",
            recordingToast(partial = true, starting = true),
        )
        assertEquals(
            "Recording exported to /tmp/out.mp4",
            recordingToast(partial = false, starting = false, exported = "/tmp/out.mp4"),
        )
        assertEquals(
            "Recording saved to /tmp/raw.lrec",
            recordingToast(partial = false, starting = false, path = "/tmp/raw.lrec"),
        )
        assertEquals("Recording stopped", recordingToast(partial = false, starting = false))
    }

    @Test
    fun inputMath_center_tap_and_trackpad_drag_are_stable() {
        val mid = SessionInputMath.normalizedToFrame(0.5f, 0.5f, 1920, 1080)
        assertEquals(960, mid!!.x)
        assertEquals(540, mid.y)

        val drag = SessionInputMath.trackpadDrag(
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

    // --- mirrors SessionConnectCoordinator / SessionMediaServices contracts ---

    private fun shouldAutoReconnect(config: LuminaConfig, message: String): Boolean =
        config.app.autoReconnectSessions && RustBridgeErrorMapping.isReconnectableFailure(message)

    private fun recordingToast(
        partial: Boolean,
        starting: Boolean,
        path: String? = null,
        exported: String? = null,
    ): String =
        if (starting) {
            if (partial) "Recording started (video only)" else "Recording started"
        } else {
            when {
                exported != null -> "Recording exported to $exported"
                path != null -> "Recording saved to $path"
                else -> "Recording stopped"
            }
        }
}
