package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionOperation
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CompanionOperationAvailabilityTest {
    @Test
    fun themeOperationLeavesWindowNavigationAvailable() {
        val operation = DesktopCompanionOperation("Theme", "running")
        assertTrue(companionOperationBlocksAction(DesktopCompanionAction("theme"), operation))
        assertTrue(companionOperationBlocksAction(DesktopCompanionAction("menu"), operation))
        assertTrue(companionOperationBlocksAction(DesktopCompanionAction("menu_action", "apps.terminal"), operation))
        assertFalse(companionOperationBlocksAction(DesktopCompanionAction("focus_window", "0xabc"), operation))
        assertFalse(companionOperationBlocksAction(DesktopCompanionAction("workspace", "2"), operation))
    }

    @Test
    fun appLaunchOperationBlocksAllNewOperationsButNotInput() {
        val operation = DesktopCompanionOperation("Launch app", "running")
        assertTrue(companionOperationBlocksAction(DesktopCompanionAction("menu_action", "apps.terminal"), operation))
        assertTrue(companionOperationBlocksAction(DesktopCompanionAction("system_menu"), operation))
        assertFalse(companionOperationBlocksAction(DesktopCompanionAction("shortcut", "semantic:fullscreen"), operation))
    }

    @Test
    fun completedOperationDoesNotBlockAnything() {
        val operation = DesktopCompanionOperation("Theme", "succeeded")
        assertFalse(companionOperationBlocksAction(DesktopCompanionAction("theme"), operation))
    }
}
