package com.lumina.ui.theme

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HostOmarchyThemeTest {
    @Test fun aShippedThemeIsMatchedByName() {
        assertEquals("tokyo-night", hostOmarchyTheme("Tokyo Night", "#000000", "#ffffff", "#ff0000")?.id)
        assertEquals("catppuccin-latte", hostOmarchyTheme("catppuccin-latte", null, null, null)?.id)
    }

    @Test fun anUnknownThemeIsDerivedFromItsColors() {
        val theme = assertNotNull(hostOmarchyTheme("My Dusk", "#101418", "#e0e6ee", "#ff8a3d"))
        assertEquals("host:my-dusk", theme.id)
        assertTrue(theme.dark)
        val scheme = theme.colorScheme()
        assertTrue(contrastRatio(scheme.primary, scheme.background) >= 4.5f, "Accent stays readable")
    }

    @Test fun unreadableOrMissingColorsKeepTheAppTheme() {
        assertNull(hostOmarchyTheme("Custom", "#777777", "#787878", "#ff0000"))
        assertNull(hostOmarchyTheme("Custom", "nope", "#ffffff", "#ff0000"))
        assertNull(hostOmarchyTheme(null, null, null, null))
    }
}
