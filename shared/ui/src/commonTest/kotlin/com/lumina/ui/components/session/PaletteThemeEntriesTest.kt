package com.lumina.ui.components.session

import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Theme entries in the palette show their own colors and say which one is on. */
class PaletteThemeEntriesTest {
    private fun snapshot(active: String?) = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = false,
        theme = active?.let { DesktopCompanionTheme(name = it, background = "#000000", foreground = "#ffffff", accent = "#ff0000") },
        menu = listOf(
            DesktopCompanionMenuItem("style", label = "Style"),
            DesktopCompanionMenuItem("style:theme", "style", "Theme"),
            DesktopCompanionMenuItem("style:theme:nord", "style:theme", "Nord", action = DesktopCompanionAction("theme", "nord")),
            DesktopCompanionMenuItem("style:theme:gruvbox", "style:theme", "Gruvbox", action = DesktopCompanionAction("theme", "gruvbox")),
            DesktopCompanionMenuItem(
                "toggle:nightlight",
                label = "Nightlight",
                action = DesktopCompanionAction("menu_action", "nightlight"),
            ),
        ),
    )

    @Test fun theActiveThemeIsMarkedCurrent() {
        val entries = companionPaletteEntries(snapshot("Gruvbox"))
        assertEquals(listOf("Gruvbox"), entries.filter { it.current }.map { it.title })
    }

    @Test fun nothingIsCurrentWithoutAHostTheme() {
        assertEquals(emptyList(), companionPaletteEntries(snapshot(null)).filter { it.current })
    }

    @Test fun themeEntriesPreviewTheirPaletteAndOtherActionsDoNot() {
        val entries = companionPaletteEntries(snapshot("Nord")).associateBy { it.title }
        assertEquals("nord", entries.getValue("Nord").themePreview()?.id)
        assertNull(entries.getValue("Nightlight").themePreview())
    }
}
