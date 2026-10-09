package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The single pending-selection owner (N11): the deck and the pickers used to
 * run one snapshot watcher and one 5-second timeout each, so a single tap could
 * arm two racing timers. One coordinator now owns request/accept/fail and at
 * most one timeout.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SessionSelectionCoordinatorTest {
    @Test fun reopeningAfterSelectionDoesNotReplayAnOldAcceptance() = runTest {
        val selection = SessionSelectionCoordinator(backgroundScope)
        selection.request("0x1")
        selection.accept("0x1")
        selection.cancel() // picker disposal
        assertNull(selection.accepted)
        selection.request("0x1")
        assertNull(selection.accepted)
        selection.accept("0x1")
        assertEquals("0x1", selection.accepted)
    }

    private fun snapshot(vararg windows: DesktopCompanionWindow) =
        DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false, windows = windows.toList())

    private fun window(address: String, focused: Boolean = false) = DesktopCompanionWindow(address, "Title", "App", 1, focused)

    @Test fun requestThenAcceptClearsPendingWithoutAFailure() = runTest {
        val selection = SessionSelectionCoordinator(backgroundScope)
        selection.request("0x1")
        assertEquals("0x1", selection.requested)

        val outcome = selection.observe(snapshot(window("0x1", focused = true)), enabled = true)

        assertNull(outcome)
        assertNull(selection.requested, "Accept clears the pending request")
        assertNull(selection.failure)
        assertEquals("0x1", selection.accepted)
        // The accepted request is terminal: a later snapshot cannot re-fail it.
        assertNull(selection.observe(snapshot(window("0x1", focused = true)), enabled = true))
        assertEquals("0x1", selection.accepted)
    }

    @Test fun timeoutMarksTheRequestFailedExactlyOnce() = runTest {
        val selection = SessionSelectionCoordinator(backgroundScope)
        selection.request("0x1")
        advanceTimeBy(SessionSelectionCoordinator.SELECTION_TIMEOUT_MILLIS)
        runCurrent()

        assertNull(selection.requested)
        assertEquals(SessionSelectionFailure.Unconfirmed, selection.failure)
        assertNull(selection.accepted)

        // Far past the timeout: exactly one verdict, no second timer fires.
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(SessionSelectionFailure.Unconfirmed, selection.failure)
        assertNull(selection.accepted)
    }

    @Test fun secondRequestReplacesTheFirstAndItsTimer() = runTest {
        val selection = SessionSelectionCoordinator(backgroundScope)
        selection.request("0x1")
        advanceTimeBy(SessionSelectionCoordinator.SELECTION_TIMEOUT_MILLIS - 1)
        selection.request("0x2")
        runCurrent()

        assertEquals("0x2", selection.requested, "The replacement request is pending")
        assertNull(selection.failure, "The first request’s timer was cancelled, not fired")
        advanceTimeBy(SessionSelectionCoordinator.SELECTION_TIMEOUT_MILLIS)
        runCurrent()
        assertNull(selection.requested)
        assertEquals(SessionSelectionFailure.Unconfirmed, selection.failure)
    }

    @Test fun observingLossOrDisabilityEndsTheRequestWithTheMatchingReason() = runTest {
        val selection = SessionSelectionCoordinator(backgroundScope)
        selection.request("0xgone")
        assertEquals(SessionSelectionFailure.WindowGone, selection.observe(snapshot(window("0x1")), enabled = true))
        assertNull(selection.requested)

        selection.request("0x1")
        assertEquals(SessionSelectionFailure.Unavailable, selection.observe(snapshot(window("0x1")), enabled = false))
        assertNull(selection.requested)

        // The failed request's timer must not fire later and overwrite the reason.
        advanceTimeBy(SessionSelectionCoordinator.SELECTION_TIMEOUT_MILLIS)
        runCurrent()
        assertEquals(SessionSelectionFailure.Unavailable, selection.failure)
    }

    @Test fun cancelDropsTheRequestWithoutAVerdict() = runTest {
        val selection = SessionSelectionCoordinator(backgroundScope)
        selection.request("0x1")
        selection.cancel()
        assertNull(selection.requested)
        assertNull(selection.failure)
        advanceTimeBy(SessionSelectionCoordinator.SELECTION_TIMEOUT_MILLIS)
        runCurrent()
        assertNull(selection.failure, "A cancelled request never reports a timeout")
    }

    @Test fun observeWithoutAPendingRequestIsInert() = runTest {
        val selection = SessionSelectionCoordinator(backgroundScope)
        assertNull(selection.observe(snapshot(window("0x1", focused = true)), enabled = true))
        assertNull(selection.requested)
        assertNull(selection.accepted)
        assertTrue(selection.failure == null)
    }
}
