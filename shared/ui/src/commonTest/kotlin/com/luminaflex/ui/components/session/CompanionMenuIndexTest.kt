package com.luminaflex.ui.components.session

import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionMenuItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionMenuIndexTest {
    private val style = DesktopCompanionMenuItem("style", label = "Style")
    private val themes = DesktopCompanionMenuItem("themes", "style", "Themes")
    private val tokyo = DesktopCompanionMenuItem("tokyo", "themes", "Tokyo Night", action = DesktopCompanionAction("theme", "tokyo-night"))

    @Test fun browseAndSearchKeepHostHierarchy() {
        val menu = CompanionMenuIndex(listOf(style, themes, tokyo))
        assertEquals(listOf(style), menu.visibleItems(null, ""))
        assertEquals(listOf(tokyo), menu.visibleItems("themes", ""))
        assertEquals(listOf(tokyo), menu.visibleItems(null, "night"))
        assertEquals("Style / Themes", menu.breadcrumb(tokyo.parentId))
        assertNull(menu.folder("tokyo"))
    }

    @Test fun malformedHostTreeCannotLoopOrDuplicateKeys() {
        val menu = CompanionMenuIndex(
            listOf(
                style,
                style.copy(label = "Duplicate"),
                DesktopCompanionMenuItem("a", "b", "A"),
                DesktopCompanionMenuItem("b", "a", "B"),
                DesktopCompanionMenuItem("orphan", "missing", "Orphan"),
            ),
        )
        assertEquals(listOf(style), menu.visibleItems(null, ""))
        assertTrue(menu.visibleItems(null, "Orphan").isEmpty())
        assertNull(menu.folder("a"))
    }

    @Test fun removedFolderIsNoLongerNavigable() {
        val menu = CompanionMenuIndex(listOf(style))
        assertNull(menu.folder("themes"))
        assertEquals(listOf(style), menu.visibleItems(null, ""))
    }

    @Test fun searchKeepsHostOrderAcrossNestedCommands() {
        val apps = DesktopCompanionMenuItem("apps", label = "Apps")
        val terminal = DesktopCompanionMenuItem("terminal", "apps", "Terminal", action = DesktopCompanionAction("menu_action", "terminal"))
        val settings = DesktopCompanionMenuItem("settings", label = "Settings")
        val appearance =
            DesktopCompanionMenuItem("appearance", "settings", "Appearance", action = DesktopCompanionAction("menu_action", "appearance"))
        val menu = CompanionMenuIndex(listOf(apps, terminal, settings, appearance))

        assertEquals(listOf(apps, settings), menu.visibleItems(null, ""))
        assertEquals(listOf(terminal), menu.visibleItems(null, "terminal"))
        assertEquals("Apps", menu.breadcrumb(terminal.parentId))
        assertEquals(listOf(terminal), menu.visibleItems("apps", "terminal"))
        assertTrue(menu.visibleItems("apps", "appearance").isEmpty())
        assertEquals(listOf(appearance), menu.visibleItems(null, "appearance"))
    }

    @Test fun destructiveLeavesRequireConfirmationClassification() {
        assertTrue(
            isDestructiveMenuItem(
                DesktopCompanionMenuItem(
                    "power-off",
                    label = "Power off",
                    action = DesktopCompanionAction("menu_action", "system.shutdown"),
                ),
            ),
        )
        assertTrue(
            isDestructiveMenuItem(
                DesktopCompanionMenuItem(
                    "update.config.apply",
                    label = "Apply update",
                    action = DesktopCompanionAction("menu_action", "update.config.apply"),
                ),
            ),
        )
        assertTrue(
            !isDestructiveMenuItem(
                DesktopCompanionMenuItem(
                    "apps.terminal",
                    label = "Terminal",
                    action = DesktopCompanionAction("menu_action", "apps.terminal"),
                ),
            ),
        )
    }
}
