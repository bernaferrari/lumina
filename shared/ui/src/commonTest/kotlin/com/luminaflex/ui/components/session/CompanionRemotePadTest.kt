package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionShortcut
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionWorkspace
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CompanionRemotePadTest {
    private val snapshot = DesktopCompanionSnapshot(1, true, capabilities = listOf("remote_navigation"), videoEnabled = false)
    private val workspaceSnapshot = snapshot.copy(
        workspaces = listOf(
            DesktopCompanionWorkspace(1, "One", active = false, windows = 0),
            DesktopCompanionWorkspace(2, "Two", active = true, windows = 1),
            DesktopCompanionWorkspace(3, "Three", active = false, windows = 0),
        ),
        shortcuts = listOf(
            DesktopCompanionShortcut("semantic:workspace_next", "Next workspace", ""),
            DesktopCompanionShortcut("semantic:workspace_previous", "Previous workspace", ""),
        ),
    )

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
        assertEquals(
            DesktopCompanionAction("shortcut", "semantic:workspace_next"),
            companionWorkspaceFlingAction(workspaceSnapshot, true, dragDistance = -60f),
        )
        assertEquals(
            DesktopCompanionAction("shortcut", "semantic:workspace_previous"),
            companionWorkspaceFlingAction(workspaceSnapshot, true, dragDistance = 60f),
        )
        assertNull(companionWorkspaceFlingAction(workspaceSnapshot, true, dragDistance = 47f))
    }

    @Test fun workspaceActionsRequireAdvertisedSemanticCapabilities() {
        assertEquals(
            DesktopCompanionAction("shortcut", "semantic:workspace_next"),
            companionWorkspaceSemanticAction(workspaceSnapshot, true, next = true),
        )
        assertNull(companionWorkspaceSemanticAction(workspaceSnapshot.copy(shortcuts = emptyList()), true, next = true))
        assertNull(companionWorkspaceSemanticAction(workspaceSnapshot, false, next = true))
        assertNull(companionWorkspaceFlingAction(workspaceSnapshot.copy(supported = false), true, -60f))
        assertNull(
            companionWorkspaceFlingAction(
                workspaceSnapshot.copy(
                    workspaces = workspaceSnapshot.workspaces.map {
                        it.copy(
                            active =
                            it.id == 1,
                        )
                    },
                ),
                true,
                60f,
            ),
        )
    }
}
