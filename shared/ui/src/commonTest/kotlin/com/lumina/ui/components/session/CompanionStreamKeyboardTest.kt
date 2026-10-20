package com.lumina.ui.components.session

import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_keyboard_target_desktop
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlin.test.*

class CompanionStreamKeyboardTest {
    @Test fun nativeTextSubmissionPreservesUnicodeWithinTheBoundedPayload() {
        assertEquals(
            listOf(SunshineInputEvent.Text("Olá 世界 🙂")),
            streamTextSubmission("Olá 世界 🙂"),
        )
        assertEquals(listOf(SunshineInputEvent.Text(" ")), streamTextSubmission(" "))
        assertTrue(streamTextSubmission("x".repeat(16 * 1024 + 1)).isEmpty())
    }

    @Test fun emptyTextSubmissionDoesNotSendAnEnterKey() {
        assertTrue(streamTextSubmission("").isEmpty())
        assertEquals(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false)), streamKeyChord(0x0D))
        assertEquals(listOf(SunshineInputEvent.Key(0x08, true), SunshineInputEvent.Key(0x08, false)), streamKeyChord(0x08))
    }

    @Test fun keyboardGateExplainsNoControllerAndWatchOnlyStates() {
        val noController = streamKeyboardGate(
            sessionInputEnabled = true,
            companionConnectionAvailable = false,
            controllerAvailable = false,
            streamLive = false,
        )
        assertFalse(noController.enabled)
        assertEquals(StreamKeyboardUnavailableReason.VideoControllerUnavailable, noController.unavailableReason)
        assertNull(noController.customUnavailableReason)

        val watchOnly = streamKeyboardGate(
            sessionInputEnabled = false,
            companionConnectionAvailable = true,
            controllerAvailable = true,
            streamLive = true,
            unavailableReason = "View-only mode. Desktop input is disabled.",
        )
        assertFalse(watchOnly.enabled)
        assertEquals(StreamKeyboardUnavailableReason.DesktopInputDisabled, watchOnly.unavailableReason)
        assertEquals("View-only mode. Desktop input is disabled.", watchOnly.customUnavailableReason)
    }

    @Test fun keyboardGateCarriesInputOverTheSessionConnectionWithTheVideoFullyStopped() {
        val gate = streamKeyboardGate(
            sessionInputEnabled = true,
            companionConnectionAvailable = true,
            controllerAvailable = true,
            streamLive = false,
        )
        assertTrue(gate.enabled)
    }

    @Test fun keyboardGatePrefersTheLiveStreamWhenBothRoutesExist() {
        val gate = streamKeyboardGate(
            sessionInputEnabled = true,
            companionConnectionAvailable = true,
            controllerAvailable = true,
            streamLive = true,
        )
        assertTrue(gate.enabled)
    }

    @Test fun sunshineOnlySessionStillNeedsItsStream() {
        val gate = streamKeyboardGate(
            sessionInputEnabled = true,
            companionConnectionAvailable = false,
            controllerAvailable = true,
            streamLive = false,
        )
        assertFalse(gate.enabled)
        assertEquals(StreamKeyboardUnavailableReason.VideoNotStreaming, gate.unavailableReason)
    }

    @Test fun visibilityAndFocusPlanClearWhenKeyboardClosesOrTextPasteIsUnavailable() {
        val enabled = streamKeyboardGate(
            sessionInputEnabled = true,
            companionConnectionAvailable = false,
            controllerAvailable = true,
            streamLive = true,
        )
        assertTrue(streamKeyboardVisibility(requestedVisible = true, gate = enabled))
        assertFalse(streamKeyboardVisibility(requestedVisible = false, gate = enabled))

        assertEquals(StreamKeyboardFocusAction.Request, streamKeyboardFocusAction(visible = true, textEntryAvailable = true))
        assertEquals(StreamKeyboardFocusAction.Clear, streamKeyboardFocusAction(visible = false, textEntryAvailable = true))
        assertEquals(StreamKeyboardFocusAction.Clear, streamKeyboardFocusAction(visible = true, textEntryAvailable = false))
    }

    @Test fun keyboardHeaderLabelResolvesTheReadableTarget() {
        assertEquals(verbatim("deploy.md — Ghostty"), streamKeyboardTargetLabel("deploy.md — Ghostty", "ghostty", null))
        // A blank title falls back to the app name, then the computer, then a plain word.
        assertEquals(verbatim("Firefox"), streamKeyboardTargetLabel("   ", "Firefox", "Studio"))
        assertEquals(verbatim("Studio"), streamKeyboardTargetLabel(null, null, "Studio"))
        assertEquals(uiText(Res.string.sui_keyboard_target_desktop), streamKeyboardTargetLabel(null, null, null))
    }
}
