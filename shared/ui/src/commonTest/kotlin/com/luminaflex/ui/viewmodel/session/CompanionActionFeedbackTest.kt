package com.luminaflex.ui.viewmodel.session

import com.luminaflex.engine.protocol.*
import kotlin.test.*

class CompanionActionFeedbackTest {
    private fun snapshot(workspace: Int, conditional: Boolean = true) = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = false,
        capabilities = if (conditional) listOf("conditional_window_move") else emptyList(),
        workspaces = listOf(DesktopCompanionWorkspace(1, "1", true, 1), DesktopCompanionWorkspace(2, "2", false, 1)),
        windows = listOf(DesktopCompanionWindow("0xabc", "Terminal", "foot", workspace, true)),
    )

    @Test fun confirmedMoveOffersConditionalUndo() {
        val feedback = companionActionFeedback(DesktopCompanionAction("move_window_to_workspace", "0xabc@2"), snapshot(1), snapshot(2))
        assertEquals("Moved to workspace 2", feedback.message)
        assertEquals("0xabc@1@2", feedback.validUndo(snapshot(2))?.target)
        assertNull(feedback.validUndo(snapshot(1)))
        assertNull(feedback.validUndo(snapshot(2, false)))
    }

    @Test fun unconfirmedMoveAndLegacyHostNeverOfferUndo() {
        val action = DesktopCompanionAction("move_window_to_workspace", "0xabc@2")
        assertNull(companionActionFeedback(action, snapshot(1), snapshot(1)).undo)
        assertNull(companionActionFeedback(action, snapshot(1), snapshot(2, false)).undo)
    }

    @Test fun keyAcceptanceDoesNotClaimAppChanged() {
        assertEquals(
            "Key sent to app",
            companionActionFeedback(DesktopCompanionAction("remote_key", "enter"), snapshot(1), snapshot(1)).message,
        )
    }

    @Test fun undoDoesNotGenerateAnotherUndo() {
        assertNull(companionActionFeedback(DesktopCompanionAction("move_window_to_workspace", "0xabc@1@2"), snapshot(2), snapshot(1)).undo)
    }
}
