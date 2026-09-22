package com.luminaflex.ui.theme

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OmarchyWebsiteThemesTest {
    @Test fun palettesPreserveReadableTextAndButtons() {
        omarchyWebsiteThemes.forEach { theme ->
            val scheme = theme.colorScheme()
            assertTrue(contrastRatio(scheme.onBackground, scheme.background) >= 4.5f, "${theme.id}: body")
            assertTrue(contrastRatio(scheme.primary, scheme.background) >= 4.5f, "${theme.id}: links")
            assertTrue(contrastRatio(scheme.onPrimary, scheme.primary) >= 4.5f, "${theme.id}: button")
            assertTrue(contrastRatio(scheme.onSurfaceVariant, scheme.surfaceContainerHigh) >= 4.5f, "${theme.id}: secondary text")
        }
    }

    @Test fun formControlsRemainLegibleOnEveryThemeSurface() {
        omarchyWebsiteThemes.forEach { theme ->
            val scheme = theme.colorScheme()
            listOf(scheme.surface, scheme.surfaceContainerLow, scheme.surfaceContainer, scheme.surfaceContainerHigh).forEach { surface ->
                assertTrue(contrastRatio(scheme.outline, surface) >= 3f, "${theme.id}: input boundary")
                assertTrue(contrastRatio(scheme.primary, surface) >= 4.5f, "${theme.id}: focus and accent text")
                assertTrue(contrastRatio(scheme.onSurface, surface) >= 4.5f, "${theme.id}: input text")
                assertTrue(contrastRatio(scheme.onSurfaceVariant, surface) >= 4.5f, "${theme.id}: placeholder")
            }
        }
    }

    @Test fun persistedPaletteIdsAreUniqueAndUnknownValuesFallBack() {
        assertEquals(22, omarchyWebsiteThemes.size)
        assertEquals(22, omarchyWebsiteThemes.map { it.id }.toSet().size)
        omarchyWebsiteThemes.forEach { assertEquals(it, omarchyWebsiteTheme("omarchy:${it.id}")) }
        assertNull(omarchyWebsiteTheme("omarchy:unknown"))
        assertNull(omarchyWebsiteTheme("dynamic"))
    }
}
