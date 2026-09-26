package com.lumina.ui.components.session

import com.lumina.engine.protocol.*
import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.*

class FineControlModelTest {
    private val snapshot = DesktopCompanionSnapshot(
        1,
        true,
        videoEnabled = false,
        generation = 2,
        revision = 9,
        workspaces = listOf(DesktopCompanionWorkspace(1, "Code", true, 2), DesktopCompanionWorkspace(2, "Logs", false, 1)),
        windows = listOf(
            DesktopCompanionWindow("a", "Project terminal", "Ghostty", 1, true),
            DesktopCompanionWindow("b", "Notes", "Editor", 1, false),
            DesktopCompanionWindow("c", "Host logs", "Ghostty", 2, false),
        ),
    )

    @Test fun windowSearchIsLocalAndDoesNotConfuseDuplicateApps() {
        val order = stableWindowOrder(emptyList(), snapshot.windows)
        assertEquals(listOf("a", "c"), windowPickerGroups(snapshot, order, "Ghostty").flatMap { it.windows }.map { it.address })
        assertEquals(listOf("c"), windowPickerGroups(snapshot, order, "Ghostty Logs").flatMap { it.windows }.map { it.address })
        assertTrue(windowPickerGroups(snapshot, order, "missing").isEmpty())
    }

    @Test fun knownEmptyWorkspacesStayListedAndSearchOnlyHidesNonMatches() {
        val empty = snapshot.copy(
            workspaces = snapshot.workspaces + DesktopCompanionWorkspace(3, "Media", false, 0),
        )
        val order = stableWindowOrder(emptyList(), empty.windows)
        // Unfiltered, every workspace the snapshot reports stays reachable (RVW-S)…
        val unfiltered = windowPickerGroups(empty, order, "")
        assertEquals(listOf(1, 2, 3), unfiltered.map { it.workspaceId })
        assertTrue(unfiltered.last().windows.isEmpty())
        // …while a search drops a workspace only when neither it nor its windows match.
        assertTrue(windowPickerGroups(empty, order, "ghostty").none { it.workspaceId == 3 })
        assertEquals(listOf(3), windowPickerGroups(empty, order, "Media").map { it.workspaceId })
    }

    @Test fun metadataRefreshPreservesOrderAndDisappearanceNeverRetargetsAnId() {
        val order = stableWindowOrder(emptyList(), snapshot.windows)
        val refreshed = snapshot.windows.reversed().map { it.copy(title = "Updated", focused = it.address == "b", x = 900) }
        assertEquals(order, stableWindowOrder(order, refreshed))
        val gone = snapshot.copy(windows = snapshot.windows.filterNot { it.address == "b" })
        assertNull(windowFocusAction(gone, "b", true))
        assertEquals(listOf("a", "c"), stableWindowOrder(order, gone.windows))
    }

    @Test fun stripNeighborsUseExactTargetsAndStopAtWorkspaceBoundaries() {
        val order = stableWindowOrder(emptyList(), snapshot.windows)
        assertNull(adjacentWindowAction(snapshot, order, -1, true))
        assertEquals(
            DesktopCompanionAction("focus_window", "b", generation = 2, revision = 9),
            adjacentWindowAction(snapshot, order, 1, true),
        )
        val last = snapshot.copy(windows = snapshot.windows.map { it.copy(focused = it.address == "b") })
        assertNull(adjacentWindowAction(last, order, 1, true))
        assertNull(adjacentWindowAction(snapshot, order, 1, false))
    }

    @Test fun multiModifierChordIsBalancedAndOneShotSelectionClears() {
        val selected = RemoteKeySelection().toggle(RemoteModifier.Ctrl).toggle(RemoteModifier.Super)
        assertEquals(
            listOf(
                SunshineInputEvent.Key(0xA2, true),
                SunshineInputEvent.Key(0x5B, true),
                SunshineInputEvent.Key(0x27, true),
                SunshineInputEvent.Key(0x27, false),
                SunshineInputEvent.Key(0x5B, false),
                SunshineInputEvent.Key(0xA2, false),
            ),
            selected.chord(0x27),
        )
        assertTrue(selected.afterKey().modifiers.isEmpty())
        assertEquals(selected.modifiers, selected.copy(sticky = true).afterKey().modifiers)
        assertEquals(setOf(RemoteModifier.Super), selected.toggle(RemoteModifier.Ctrl).modifiers)
    }
}
