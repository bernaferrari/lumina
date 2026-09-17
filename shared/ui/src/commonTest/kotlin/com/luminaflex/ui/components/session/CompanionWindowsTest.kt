package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.*
import kotlin.test.*

class CompanionWindowsTest {
    private val snapshot = DesktopCompanionSnapshot(
        schema = 1, supported = true, videoEnabled = false,
        workspaces = listOf(DesktopCompanionWorkspace(1, "web", true, 2), DesktopCompanionWorkspace(2, "code", false, 1)),
        windows = listOf(
            DesktopCompanionWindow("a", "Browser", "Chromium", 1, false),
            DesktopCompanionWindow("b", "Project", "Editor", 2, false),
            DesktopCompanionWindow("c", "Terminal", "Alacritty", 1, true),
        ),
    )
    @Test fun browsingFollowsWorkspaceAndPrioritizesFocusedWindow() {
        assertEquals(listOf("c", "a"), companionVisibleWindows(snapshot, "", false).map { it.address })
        assertEquals(listOf("b"), companionVisibleWindows(snapshot.copy(workspaces = snapshot.workspaces.map { it.copy(active = it.id == 2) }), "", false).map { it.address })
    }
    @Test fun searchAndExplicitAllCanReachOtherWorkspaces() {
        assertEquals(listOf("b"), companionVisibleWindows(snapshot, " EDITOR ", false).map { it.address })
        assertEquals(3, companionVisibleWindows(snapshot, "", true).size)
    }
    @Test fun missingWorkspaceDoesNotHideWindows() {
        assertEquals(3, companionVisibleWindows(snapshot.copy(workspaces = emptyList()), "", false).size)
    }
}
