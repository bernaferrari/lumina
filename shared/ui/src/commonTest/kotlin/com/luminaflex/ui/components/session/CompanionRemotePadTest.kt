package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CompanionRemotePadTest {
    private val snapshot = DesktopCompanionSnapshot(1, true, capabilities = listOf("remote_navigation"), videoEnabled = false)

    @Test fun commonActionsRequireFocusedWindowAndCurrentHostMetadata() {
        val host = snapshot.copy(
            windows = listOf(com.luminaflex.engine.protocol.DesktopCompanionWindow("0xabc", "A", "app", 1, true)),
            shortcuts = listOf(com.luminaflex.engine.protocol.DesktopCompanionShortcut("semantic:fullscreen", "Fullscreen", "")),
        )
        assertEquals("semantic:fullscreen", companionQuickAction(host, true, "semantic:fullscreen")?.target)
        assertNull(companionQuickAction(host, false, "semantic:fullscreen"))
        assertNull(companionQuickAction(host.copy(shortcuts = emptyList()), true, "semantic:fullscreen"))
        assertNull(companionQuickAction(host.copy(windows = emptyList()), true, "semantic:fullscreen"))
        assertNull(companionQuickAction(host, true, "semantic:floating"))
    }

    @Test fun swipesUseDominantAxisAndRequireIntentionalTravel() {
        assertEquals("up", companionRemoteDirection(8f, -60f, 36f))
        assertEquals("down", companionRemoteDirection(-9f, 60f, 36f))
        assertEquals("left", companionRemoteDirection(-60f, 12f, 36f))
        assertEquals("right", companionRemoteDirection(60f, -12f, 36f))
        assertNull(companionRemoteDirection(20f, 25f, 36f))
        assertNull(companionRemoteDirection(Float.NaN, 80f, 36f))
        assertNull(companionRemoteDirection(80f, 0f, 0f))
    }

    @Test fun windowsAndAppModesNeverShareAnActionType() {
        assertEquals("focus_left", companionRemoteAction(snapshot, true, false, "left")?.type)
        val app = companionRemoteAction(snapshot, true, true, "left")
        assertEquals("remote_key", app?.type)
        assertEquals("left", app?.target)
        assertNull(companionRemoteAction(snapshot, true, false, "enter"))
        assertNull(companionRemoteAction(snapshot, true, false, "escape"))
    }

    @Test fun capabilityLossDoesNotSilentlyFallBackToWindowNavigation() {
        assertNull(companionRemoteAction(snapshot.copy(capabilities = emptyList()), true, true, "left"))
        assertEquals("focus_left", companionRemoteAction(snapshot.copy(capabilities = emptyList()), true, false, "left")?.type)
    }

    @Test fun pausedOrUnsupportedSessionsSendNothing() {
        assertNull(companionRemoteAction(snapshot, false, false, "up"))
        assertNull(companionRemoteAction(snapshot, false, true, "enter"))
        assertNull(companionRemoteAction(snapshot.copy(supported = false), true, true, "enter"))
    }

    @Test fun appKeysAreStrictlyAllowlisted() {
        listOf("enter", "escape", "tab", "backspace").forEach { key ->
            assertEquals(key, companionRemoteAction(snapshot, true, true, key)?.target)
        }
        listOf("text", "super", "exec", "left; exec", "", "ENTER").forEach { key ->
            assertNull(companionRemoteAction(snapshot, true, true, key))
        }
    }

    @Test fun workspaceStripSwipesCommitOneAdjacentWorkspaceAndCancelShortTravel() {
        assertEquals(2, companionWorkspaceTargetIndex(activeIndex = 1, dragDistance = -60f, workspaceCount = 3))
        assertEquals(0, companionWorkspaceTargetIndex(activeIndex = 1, dragDistance = 60f, workspaceCount = 3))
        assertNull(companionWorkspaceTargetIndex(activeIndex = 1, dragDistance = 47f, workspaceCount = 3))
    }
}
