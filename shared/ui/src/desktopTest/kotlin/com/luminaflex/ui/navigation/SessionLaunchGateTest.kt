package com.luminaflex.ui.navigation

import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.ui.viewmodel.session.SessionCredentialKind
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionLaunchGateTest {
    private fun request() = PendingSessionLaunch(
        "office",
        false,
        ConnectionProfile(id = "office", hostId = "office", name = "Office"),
        SessionCredentialKind.VNC,
    )

    @Test fun cancelStaysOnCurrentScreenAndRejectsStaleDialogSubmission() {
        val gate = SessionLaunchGate()
        val pending = request()
        assertTrue(gate.begin())
        gate.offer(pending)
        gate.finishResolving()
        assertFalse(gate.begin())
        gate.cancel()
        assertNull(gate.pending)
        assertFalse(gate.take(pending), "A dismissed dialog must not launch a session")
        assertTrue(gate.begin(), "Cancel must allow connecting again")
    }

    @Test fun duplicateRequestsAndSubmissionsOnlyLaunchOnce() {
        val gate = SessionLaunchGate()
        assertTrue(gate.begin())
        assertFalse(gate.begin())
        val pending = request()
        gate.offer(pending)
        gate.finishResolving()
        assertTrue(gate.take(pending))
        assertFalse(gate.take(pending))
    }
}
