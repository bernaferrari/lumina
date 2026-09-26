package com.lumina.ui.components.session

import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionControlDeckModelTest {
    private val theme = DesktopCompanionTheme("Garden", "#111311", "#E6E8DB", "#BBC986")

    @Test fun hostThemeIsDroppedWhenMatchHostIsOff() {
        assertNull(resolveHostTheme(theme, matchHostTheme = false))
    }

    @Test fun hostThemePassesThroughOnlyWhenMatchHostIsOn() {
        assertEquals(theme, resolveHostTheme(theme, matchHostTheme = true))
        assertNull(resolveHostTheme(null, matchHostTheme = true))
        assertNull(resolveHostTheme(null, matchHostTheme = false))
    }

    @Test fun narrowHeadersCollapseTheWorkspaceStrip() {
        assertTrue(compactSessionHeader(412.dp))
        assertTrue(compactSessionHeader(599.dp))
        assertFalse(compactSessionHeader(600.dp))
    }

    @Test fun deckShortcutModifiersDemandExactlyCtrlAlt() {
        assertTrue(deckShortcutModifiers(ctrl = true, alt = true, shift = false, meta = false))
        // Shift and Super both make the chord the remote's own; it must pass through.
        assertFalse(deckShortcutModifiers(ctrl = true, alt = true, shift = true, meta = false))
        assertFalse(deckShortcutModifiers(ctrl = true, alt = true, shift = false, meta = true))
        assertFalse(deckShortcutModifiers(ctrl = true, alt = true, shift = true, meta = true))
        assertFalse(deckShortcutModifiers(ctrl = false, alt = true, shift = false, meta = false))
        assertFalse(deckShortcutModifiers(ctrl = true, alt = false, shift = false, meta = false))
    }

    @Test fun windowsRoutesToTheSidebarOnWideLayouts() {
        assertEquals(DeckWindowsNavigation(sidebarShown = true, toolPage = "deck"), deckWindowsNavigation(wide = true, false, "deck"))
        assertEquals(DeckWindowsNavigation(sidebarShown = false, toolPage = null), deckWindowsNavigation(wide = true, true, "deck"))
    }

    @Test fun windowsRoutesToTheOverviewOnNarrowLayouts() {
        assertEquals(DeckWindowsNavigation(sidebarShown = false, toolPage = "overview"), deckWindowsNavigation(wide = false, false, null))
        assertEquals(DeckWindowsNavigation(sidebarShown = true, toolPage = "overview"), deckWindowsNavigation(wide = false, true, "deck"))
    }
}
