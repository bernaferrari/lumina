package com.luminaflex.ui.components.session

import com.luminaflex.domain.model.*
import com.luminaflex.engine.protocol.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.*

class CompanionFavoritesTest {
    private val shortcut = CompanionFavorite(CompanionFavoriteSource.SHORTCUT, "terminal", "Terminal")
    private val menu = CompanionFavorite(CompanionFavoriteSource.MENU, "night", "Night light")

    @Test fun favoritesPersistInOrderAndStayIsolatedByHost() {
        val viewer = ViewerSettings().toggleCompanionFavorite("a", shortcut)
            .toggleCompanionFavorite("a", menu).toggleCompanionFavorite("b", menu)
        val restored = Json.decodeFromString<LuminaConfig>(Json.encodeToString(LuminaConfig(viewer = viewer)))
        assertEquals(listOf(shortcut, menu), restored.viewer.companionFavorites["a"])
        val removed = restored.viewer.toggleCompanionFavorite("a", shortcut)
        assertEquals(listOf(menu), removed.companionFavorites["a"])
        assertEquals(listOf(menu), removed.companionFavorites["b"])
        assertFalse(removed.toggleCompanionFavorite("a", menu).companionFavorites.containsKey("a"))
    }

    @Test fun changedLabelsStillToggleTheSameFavoriteAndSourcesDoNotCollide() {
        val viewer = ViewerSettings().toggleCompanionFavorite("a", shortcut)
            .toggleCompanionFavorite("a", shortcut.copy(source = CompanionFavoriteSource.MENU))
        assertEquals(2, viewer.companionFavorites["a"]?.size)
        val removed = viewer.toggleCompanionFavorite("a", shortcut.copy(label = "Renamed"))
        assertEquals(CompanionFavoriteSource.MENU, removed.companionFavorites["a"]?.single()?.source)
    }

    @Test fun unavailableOrInvalidMenuEntriesCannotExecuteSavedActions() {
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = false,
            menu = listOf(
                DesktopCompanionMenuItem(
                    "night",
                    parentId = "missing",
                    label = "Night",
                    action = DesktopCompanionAction("menu_action", "night"),
                ),
            ),
        )
        assertNull(resolveFavoriteAction(menu, snapshot))
        assertNull(resolveFavoriteAction(shortcut, snapshot))
    }

    @Test fun favoritesResolveOnlyFromCurrentSupportedMetadata() {
        val action = DesktopCompanionAction("menu_action", "night")
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = false,
            shortcuts = listOf(DesktopCompanionShortcut("terminal", "Terminal", "Super + Enter")),
            menu = listOf(DesktopCompanionMenuItem("night", label = "Night", action = action)),
        )
        assertEquals(action, resolveFavoriteAction(menu, snapshot))
        assertEquals(DesktopCompanionAction("shortcut", "terminal"), resolveFavoriteAction(shortcut, snapshot))
        assertNull(resolveFavoriteAction(menu, snapshot.copy(supported = false)))
        assertNull(resolveFavoriteAction(menu, snapshot.copy(menu = emptyList())))
    }

    @Test fun movePreservesHostScopeAndClampsAtDeckEdges() {
        val first = CompanionFavorite(CompanionFavoriteSource.SHORTCUT, "a", "A")
        val second = CompanionFavorite(CompanionFavoriteSource.SHORTCUT, "b", "B")
        val third = CompanionFavorite(CompanionFavoriteSource.MENU, "c", "C")
        val settings = ViewerSettings().copy(companionFavorites = mapOf("host-a" to listOf(first, second, third)))

        val moved = settings.moveCompanionFavorite("host-a", second.key, -1)
        assertEquals(listOf(second, first, third), moved.companionFavorites.getValue("host-a"))
        assertFalse(moved.companionFavorites.containsKey("host-b"))
        assertEquals(moved, moved.moveCompanionFavorite("host-a", second.key, -10))
        assertEquals(
            listOf(second, third, first),
            moved.moveCompanionFavorite("host-a", first.key, 10).companionFavorites.getValue("host-a"),
        )
    }

    @Test fun deckLayoutPersistsPerHostAndUnknownIdsFailClosedToAutomatic() {
        val saved = ViewerSettings().setCompanionDeckLayout("host-a", CompanionDeckLayout.THREE_COLUMNS)
        val restored = Json.decodeFromString<LuminaConfig>(Json.encodeToString(LuminaConfig(viewer = saved))).viewer

        assertEquals(CompanionDeckLayout.THREE_COLUMNS, restored.companionDeckLayout("host-a"))
        assertEquals(CompanionDeckLayout.AUTO, restored.companionDeckLayout("host-b"))
        assertEquals(
            CompanionDeckLayout.AUTO,
            restored.copy(companionDeckLayouts = mapOf("host-a" to "future_layout")).companionDeckLayout("host-a"),
        )
        assertEquals(
            CompanionDeckLayout.THREE_COLUMNS,
            restored.setCompanionDeckLayout("host-b", CompanionDeckLayout.THREE_COLUMNS).companionDeckLayout("host-b"),
        )
    }

    @Test fun blankHostCannotCreateADeckLayoutPreference() {
        val settings = ViewerSettings().setCompanionDeckLayout("", CompanionDeckLayout.TWO_COLUMNS)
        assertTrue(settings.companionDeckLayouts.isEmpty())
        assertEquals(CompanionDeckLayout.AUTO, settings.companionDeckLayout(""))
    }
}
