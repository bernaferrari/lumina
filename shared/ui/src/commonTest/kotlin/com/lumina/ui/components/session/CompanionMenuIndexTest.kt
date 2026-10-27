package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionMenuIndexTest {
    @Test fun exactAppNameRanksBeforeLongerNamesRegardlessOfHostOrder() {
        val bot = DesktopCompanionMenuItem(
            "bot",
            label = "Grok Bot",
            action = DesktopCompanionAction("menu_action", "apps.app.app:491e46a2601055f2b87095310b48e400"),
        )
        val terminal = DesktopCompanionMenuItem(
            "terminal",
            label = "Grok",
            action = DesktopCompanionAction("menu_action", "apps.app.agent:grok"),
        )
        assertEquals(listOf(terminal, bot), CompanionMenuIndex(listOf(bot, terminal)).visibleItems(null, " GROK "))
        val installer = DesktopCompanionMenuItem(
            "installer",
            label = "Grok",
            action = DesktopCompanionAction("menu_action", "install.ai.grok"),
        )
        assertEquals(listOf(bot, installer), CompanionMenuIndex(listOf(installer, bot)).visibleItems(null, "grok"))
    }

    @Test fun installedAppIsTheDefaultSearchResultInsteadOfItsInstaller() {
        val install = DesktopCompanionMenuItem("install", label = "Install")
        val apps = DesktopCompanionMenuItem("apps", label = "Apps")
        val installer = DesktopCompanionMenuItem(
            "grok-installer",
            "install",
            "Grok Bot",
            action = DesktopCompanionAction("menu_action", "install.ai.grok-bot"),
        )
        val launch = DesktopCompanionMenuItem(
            "grok-app",
            "apps",
            "Grok Bot",
            action = DesktopCompanionAction("menu_action", "apps.app.app:491e46a2601055f2b87095310b48e400"),
        )
        val menu = CompanionMenuIndex(listOf(install, installer, apps, launch))
        assertEquals(listOf(launch, installer), menu.visibleItems(null, "grok"))
        assertEquals(listOf(installer), menu.visibleItems("install", "grok"))
    }

    @Test fun configuredTerminalAgentLaunchRanksBeforeItsDefaultSelector() {
        val setup = DesktopCompanionMenuItem("setup", label = "Setup")
        val choice = DesktopCompanionMenuItem(
            "setup.default.agent.grok",
            "setup",
            "Grok ✓",
            action = DesktopCompanionAction("menu_action", "setup.default.agent.grok"),
        )
        val apps = DesktopCompanionMenuItem("apps", label = "Apps")
        val launch = DesktopCompanionMenuItem(
            "apps.app.agent:grok",
            "apps",
            "Grok",
            description = "Open in terminal",
            action = DesktopCompanionAction("menu_action", "apps.app.agent:grok"),
        )
        val menu = CompanionMenuIndex(listOf(setup, choice, apps, launch))
        assertEquals(listOf(launch, choice), menu.visibleItems(null, "grok"))
        assertEquals("Default agent: Grok ✓", companionMenuActionLabel(choice, "Install %1\$s", "Default agent: %1\$s"))
        assertEquals("Grok", companionMenuActionLabel(launch, "Install %1\$s", "Default agent: %1\$s"))
    }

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
