package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CompanionWorkspaceActionsTest {
    private val snapshot = DesktopCompanionSnapshot(1, true, capabilities = listOf("remote_navigation"), videoEnabled = false)

    @Test fun commonActionsRequireFocusedWindowAndCurrentHostMetadata() {
        val host = snapshot.copy(
            windows = listOf(com.lumina.engine.protocol.DesktopCompanionWindow("0xabc", "A", "app", 1, true)),
            shortcuts = listOf(com.lumina.engine.protocol.DesktopCompanionShortcut("semantic:fullscreen", "Fullscreen", "")),
        )
        assertEquals("semantic:fullscreen", companionQuickAction(host, true, "semantic:fullscreen")?.target)
        assertNull(companionQuickAction(host, false, "semantic:fullscreen"))
        assertNull(companionQuickAction(host.copy(shortcuts = emptyList()), true, "semantic:fullscreen"))
        assertNull(companionQuickAction(host.copy(windows = emptyList()), true, "semantic:fullscreen"))
        assertNull(companionQuickAction(host, true, "semantic:floating"))
    }

    @Test fun directWorkspaceSelectionRequiresLiveSupportedSessionAndPositiveTarget() {
        assertEquals("2", companionWorkspaceTargetAction(snapshot, true, 2)?.target)
        assertNull(companionWorkspaceTargetAction(snapshot, false, 2))
        assertNull(companionWorkspaceTargetAction(snapshot.copy(supported = false), true, 2))
        assertNull(companionWorkspaceTargetAction(snapshot, true, 0))
        assertNull(companionWorkspaceTargetAction(snapshot, true, -1))
    }
}
