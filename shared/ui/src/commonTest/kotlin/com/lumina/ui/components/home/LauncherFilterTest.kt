package com.lumina.ui.components.home

import kotlin.test.Test
import kotlin.test.assertEquals

/** The home launcher: computers first, then actions; themes only once you type. */
class LauncherFilterTest {
    private val entries = listOf(
        ComputerSearchEntry("theme:gruvbox", "Gruvbox", "Theme", LauncherKind.Theme) {},
        ComputerSearchEntry("action:settings", "Settings", "Appearance, connections", LauncherKind.Action) {},
        ComputerSearchEntry("lumina:studio", "Studio", "Lumina · Linux PC") {},
        ComputerSearchEntry("theme:nord", "Nord", "Theme", LauncherKind.Theme) {},
    )

    @Test fun anEmptyLauncherIsForGoingSomewhere() {
        assertEquals(listOf("lumina:studio", "action:settings"), filterLauncher(entries, " ").map { it.id })
    }

    @Test fun typingAThemeNameFindsIt() {
        assertEquals(listOf("theme:gruvbox"), filterLauncher(entries, "gruv").map { it.id })
    }

    @Test fun themeListsEveryThemeAndComputersStillLead() {
        assertEquals(listOf("theme:gruvbox", "theme:nord"), filterLauncher(entries, "theme").map { it.id })
        assertEquals(
            listOf("lumina:studio", "action:settings"),
            filterLauncher(entries, "s").filter {
                it.kind != LauncherKind.Theme
            }.map { it.id },
        )
    }
}
