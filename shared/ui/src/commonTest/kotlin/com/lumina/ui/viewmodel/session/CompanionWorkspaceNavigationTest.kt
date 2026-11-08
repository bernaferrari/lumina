package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import kotlin.test.Test
import kotlin.test.assertEquals

class CompanionWorkspaceNavigationTest {
    private fun desktop(active: Int) = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = false,
        workspaces = listOf(1, 2, 3).map { DesktopCompanionWorkspace(it, "$it", it == active, if (it == 1) 1 else 0) },
    )

    @Test fun nextAndPreviousIncludeEmptyDeclaredSlotsAndWrap() {
        for ((type, active, expected) in listOf(
            Triple("workspace_next", 1, "2"),
            Triple("workspace_previous", 1, "3"),
            Triple("workspace_next", 3, "1"),
            Triple("workspace_previous", 3, "2"),
        )) {
            val action = DesktopCompanionAction(type, actionId = "request-1", generation = 7, revision = 9)
            val resolved = action.withWorkspaceTarget(desktop(active))
            assertEquals(action.copy(type = "workspace", target = expected), resolved)
        }
    }

    @Test fun navigationStaysOnActiveMonitor() {
        val snapshot = desktop(3).copy(
            workspaces = listOf(
                DesktopCompanionWorkspace(1, "1", false, 0, monitor = "DP-1"),
                DesktopCompanionWorkspace(3, "3", true, 1, monitor = "DP-1"),
                DesktopCompanionWorkspace(11, "11", false, 1, monitor = "eDP-1"),
            ),
        )
        assertEquals("1", DesktopCompanionAction("workspace_next").withWorkspaceTarget(snapshot).target)
    }

    @Test fun unrelatedActionsAndMissingWorkspaceStateAreNotInvented() {
        val focus = DesktopCompanionAction("focus_window", "window-1")
        assertEquals(focus, focus.withWorkspaceTarget(desktop(1)))
        val next = DesktopCompanionAction("workspace_next")
        assertEquals(next, next.withWorkspaceTarget(null))
    }
}
