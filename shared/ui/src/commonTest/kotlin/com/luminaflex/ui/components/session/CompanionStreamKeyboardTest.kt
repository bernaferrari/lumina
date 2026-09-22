package com.luminaflex.ui.components.session

import com.luminaflex.engine.sunshine.SunshineInputEvent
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
            controllerAvailable = false,
            streamLive = false,
        )
        assertFalse(noController.enabled)
        assertEquals(StreamKeyboardUnavailableReason.VideoControllerUnavailable, noController.unavailableReason)
        assertNull(noController.customUnavailableReason)

        val watchOnly = streamKeyboardGate(
            sessionInputEnabled = false,
            controllerAvailable = true,
            streamLive = true,
            unavailableReason = "View-only mode. Desktop input is disabled.",
        )
        assertFalse(watchOnly.enabled)
        assertEquals(StreamKeyboardUnavailableReason.DesktopInputDisabled, watchOnly.unavailableReason)
        assertEquals("View-only mode. Desktop input is disabled.", watchOnly.customUnavailableReason)
    }

    @Test fun visibilityAndFocusPlanClearWhenKeyboardClosesOrTextPasteIsUnavailable() {
        val enabled = streamKeyboardGate(sessionInputEnabled = true, controllerAvailable = true, streamLive = true)
        assertTrue(streamKeyboardVisibility(requestedVisible = true, gate = enabled))
        assertFalse(streamKeyboardVisibility(requestedVisible = false, gate = enabled))

        assertEquals(StreamKeyboardFocusAction.Request, streamKeyboardFocusAction(visible = true, textEntryAvailable = true))
        assertEquals(StreamKeyboardFocusAction.Clear, streamKeyboardFocusAction(visible = false, textEntryAvailable = true))
        assertEquals(StreamKeyboardFocusAction.Clear, streamKeyboardFocusAction(visible = true, textEntryAvailable = false))
    }
}
