package com.lumina.ui.components.session

import com.lumina.engine.sunshine.SunshineInputEvent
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
        assertNull(noController.route)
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
        assertNull(watchOnly.route)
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
        assertEquals(StreamKeyboardRoute.SESSION_CONNECTION, gate.route)
    }

    @Test fun keyboardGatePrefersTheLiveStreamWhenBothRoutesExist() {
        val gate = streamKeyboardGate(
            sessionInputEnabled = true,
            companionConnectionAvailable = true,
            controllerAvailable = true,
            streamLive = true,
        )
        assertTrue(gate.enabled)
        assertEquals(StreamKeyboardRoute.SUNSHINE_STREAM, gate.route)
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

    @Test fun literalInputSinkDispatchesByTheGatesLiveRoute() {
        val chord = listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false))
        val sunshine = mutableListOf<List<SunshineInputEvent>>()
        val session = mutableListOf<List<SunshineInputEvent>>()

        literalInputSink(
            streamKeyboardGate(
                sessionInputEnabled = true,
                companionConnectionAvailable = false,
                controllerAvailable = true,
                streamLive = true,
            ),
            sunshineStream = sunshine::add,
            sessionConnection = session::add,
        )(chord)
        assertEquals(chord, sunshine.single())
        assertTrue(session.isEmpty(), "A live stream carries the input, not the session connection")

        literalInputSink(
            streamKeyboardGate(
                sessionInputEnabled = true,
                companionConnectionAvailable = true,
                controllerAvailable = true,
                streamLive = false,
            ),
            sunshineStream = sunshine::add,
            sessionConnection = session::add,
        )(chord)
        assertEquals(chord, session.single())
        assertEquals(1, sunshine.size, "The video-free route must not touch the Sunshine stream")

        // An unavailable gate drops the batch into no sink; its reason explains why.
        literalInputSink(
            streamKeyboardGate(
                sessionInputEnabled = false,
                companionConnectionAvailable = false,
                controllerAvailable = true,
                streamLive = false,
            ),
            sunshineStream = sunshine::add,
            sessionConnection = session::add,
        )(chord)
        assertEquals(1, sunshine.size)
        assertEquals(1, session.size)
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

    @Test fun submittingMovesTheDraftToPendingInsteadOfDroppingIt() {
        val submitted = streamKeyboardSubmit(StreamKeyboardDraftState(draft = "deploy notes"), "deploy notes")
        assertEquals(StreamKeyboardDraftState(draft = "", pending = "deploy notes"), submitted)
        assertEquals(StreamKeyboardDraftState(draft = "half"), streamKeyboardSubmit(StreamKeyboardDraftState(draft = "half"), ""))
    }

    @Test fun onlyADeliveryConfirmationClearsPendingText() {
        val pending = StreamKeyboardDraftState(draft = "", pending = "deploy notes")
        assertEquals(StreamKeyboardDraftState(), streamKeyboardDeliveryConfirmed(pending))
    }

    @Test fun retryReemitsThePendingTextAndKeepsItRecoverable() {
        val (state, text) = streamKeyboardRetry(StreamKeyboardDraftState(draft = "next", pending = "deploy notes"))!!
        assertEquals("deploy notes", text)
        assertEquals(StreamKeyboardDraftState(draft = "next", pending = "deploy notes"), state)
        assertNull(streamKeyboardRetry(StreamKeyboardDraftState(draft = "next")))
    }

    @Test fun editingPullsPendingTextBackIntoTheDraft() {
        assertEquals(
            StreamKeyboardDraftState(draft = "deploy notes"),
            streamKeyboardEditPending(StreamKeyboardDraftState(draft = "", pending = "deploy notes")),
        )
        assertEquals(
            StreamKeyboardDraftState(draft = "untouched"),
            streamKeyboardEditPending(StreamKeyboardDraftState(draft = "untouched")),
        )
    }
}
