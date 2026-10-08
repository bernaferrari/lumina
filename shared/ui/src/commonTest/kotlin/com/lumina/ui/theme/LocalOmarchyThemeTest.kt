package com.lumina.ui.theme

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The automatic appearance follows the Omarchy theme of the computer Lumina runs on. */
class LocalOmarchyThemeTest {
    private val colors = """
        accent = "#7aa2f7"
        cursor = "#c0caf5"
        foreground = "#a9b1d6"
        background = "#1a1b26"
        selection_foreground = "#c0caf5"
    """.trimIndent()

    @Test fun aShippedThemeIsRecognizedByItsDirectoryName() {
        assertEquals("tokyo-night", parseOmarchyColors(colors, "tokyo-night")?.id)
    }

    @Test fun anUnknownThemeIsDerivedFromItsColors() {
        val theme = assertNotNull(parseOmarchyColors(colors.replace("#1a1b26", "#101418"), "my-dusk"))
        assertTrue(theme.dark)
        assertEquals(0xFF101418.toInt(), theme.background.value.shr(32).toInt())
    }

    @Test fun legacyKeysAndQuotesAreAccepted() {
        val legacy = "background_color='#fffcf0'\nforeground_color = '#100f0f'\naccent_color=\"#205ea6\""
        assertEquals("flexoki-light", parseOmarchyColors(legacy, "Flexoki Light")?.id)
        assertFalse(parseOmarchyColors(legacy, "flexoki-light")!!.dark)
    }

    @Test fun unreadableFilesKeepTheAppTheme() {
        assertNull(parseOmarchyColors("", "custom"))
        assertNull(parseOmarchyColors("background = \"#777777\"\nforeground = \"#787878\"\naccent = \"#ff0000\"", "custom"))
    }

    @Test fun onlyTheDefaultAppearanceIsAutomatic() {
        assertTrue(isAutomaticAppearance("omarchy", "system"))
        assertFalse(isAutomaticAppearance("omarchy", "dark"), "A forced mode is a choice")
        assertFalse(isAutomaticAppearance("omarchy:nord", "dark"), "A named theme is a choice")
        assertFalse(isAutomaticAppearance("cobalt", "system"))
    }
}
