package com.luminaflex.ui.components.session

import com.luminaflex.domain.model.CompanionDeckLayout
import com.luminaflex.engine.protocol.*
import kotlin.test.*

class CompanionActionDeckTest {
    @Test fun starterDeckUsesOnlyAdvertisedSemanticActionsInPredictableOrder() {
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = false,
            shortcuts = listOf(
                DesktopCompanionShortcut("semantic:menu", "My menu", ""),
                DesktopCompanionShortcut("semantic:scratchpad", "Scratchpad", ""),
                DesktopCompanionShortcut("bind-custom", "Custom command", "Super + X"),
                DesktopCompanionShortcut("semantic:workspace_next", "Next", ""),
            ),
        )
        assertEquals(
            listOf("semantic:workspace_next", "semantic:scratchpad", "semantic:menu"),
            starterDeck(snapshot).map { it.id },
        )
        assertTrue(starterDeck(snapshot.copy(supported = false)).isEmpty())
        assertTrue(starterDeck(snapshot.copy(shortcuts = emptyList())).isEmpty())
    }

    @Test fun catalogExcludesFoldersOrphanedMenuActionsAndDuplicateShortcutIds() {
        val action = DesktopCompanionAction("menu_action", "nightlight")
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = false,
            shortcuts = listOf(DesktopCompanionShortcut("same", "Original", ""), DesktopCompanionShortcut("same", "Duplicate", "")),
            menu = listOf(
                DesktopCompanionMenuItem("folder", label = "Display"),
                DesktopCompanionMenuItem("night", parentId = "folder", label = "Night light", action = action),
                DesktopCompanionMenuItem("orphan", parentId = "missing", label = "Orphan", action = action),
            ),
        )
        val catalog = deckCatalog(snapshot)
        assertEquals(listOf("same", "night"), catalog.map { it.id })
        assertEquals(action, resolveFavoriteAction(catalog.last(), snapshot))
        assertNull(resolveFavoriteAction(catalog.last(), snapshot.copy(menu = emptyList())))
    }

    @Test fun savedColumnPreferenceNeverExceedsWhatTheSurfaceCanFit() {
        assertEquals(1, companionDeckColumnCount(CompanionDeckLayout.THREE_COLUMNS, 280f, 1f))
        assertEquals(2, companionDeckColumnCount(CompanionDeckLayout.THREE_COLUMNS, 390f, 1f))
        assertEquals(3, companionDeckColumnCount(CompanionDeckLayout.THREE_COLUMNS, 844f, 1f))
        assertEquals(1, companionDeckColumnCount(CompanionDeckLayout.ONE_COLUMN, 844f, 1f))
        assertEquals(2, companionDeckColumnCount(CompanionDeckLayout.AUTO, 390f, 1f))
        assertEquals(1, companionDeckColumnCount(CompanionDeckLayout.TWO_COLUMNS, 390f, 2f))
    }
}
