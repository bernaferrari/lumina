package com.luminaflex.ui.components.session

import androidx.compose.ui.graphics.Color
import com.luminaflex.engine.protocol.DesktopCompanionTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FineControlColorTest {
    @Test
    fun nearThresholdLightHostRemainsReadableOnRaisedSurfaces() {
        assertReadableTheme("#FFFFFF", "#767676", "#767676")
    }

    @Test
    fun nearThresholdDarkHostRemainsReadableOnRaisedSurfaces() {
        assertReadableTheme("#000000", "#757575", "#757575")
    }

    @Test
    fun brightAccentDoesNotWashOutTextOnItsContainer() {
        assertReadableTheme("#000000", "#757575", "#F9E2AF")
        assertReadableTheme("#FFFFFF", "#767676", "#143E82")
    }

    @Test
    fun midtoneHostReducesElevationBeforeSacrificingTextContrast() {
        assertReadableTheme("#777777", "#000000", "#000000")
        assertReadableTheme("#757575", "#FFFFFF", "#FFFFFF")
    }

    private fun assertReadableTheme(background: String, foreground: String, accent: String) {
        val theme = companionTheme(DesktopCompanionTheme("Custom", background, foreground, accent))
        // Exercise an accepted custom theme, not the high-contrast fallback.
        assertEquals(Color(0xFF000000L or background.removePrefix("#").toLong(16)), theme.background)
        assertEquals(Color(0xFF000000L or foreground.removePrefix("#").toLong(16)), theme.foreground)
        val scheme = fineControlColorScheme(theme)
        val surfaces = mapOf(
            "background" to scheme.background,
            "surface" to scheme.surface,
            "lowest" to scheme.surfaceContainerLowest,
            "low" to scheme.surfaceContainerLow,
            "container" to scheme.surfaceContainer,
            "high" to scheme.surfaceContainerHigh,
            "highest" to scheme.surfaceContainerHighest,
        )
        surfaces.forEach { (name, surface) ->
            assertContrast("$name body", surface, scheme.onSurface)
            assertContrast("$name secondary label", surface, scheme.onSurfaceVariant)
            assertContrast("$name accent label", surface, scheme.primary)
            assertContrast("$name error label", surface, scheme.error)
        }
        listOf(
            Triple("primary button", scheme.primary, scheme.onPrimary),
            Triple("primary container", scheme.primaryContainer, scheme.onPrimaryContainer),
            Triple("secondary button", scheme.secondary, scheme.onSecondary),
            Triple("secondary container", scheme.secondaryContainer, scheme.onSecondaryContainer),
            Triple("tertiary button", scheme.tertiary, scheme.onTertiary),
            Triple("tertiary container", scheme.tertiaryContainer, scheme.onTertiaryContainer),
            Triple("error", scheme.error, scheme.onError),
            Triple("error container", scheme.errorContainer, scheme.onErrorContainer),
        ).forEach { (name, surface, text) -> assertContrast(name, surface, text) }
    }

    private fun assertContrast(name: String, background: Color, foreground: Color) {
        val contrast = companionContrastRatio(background, foreground)
        assertTrue(contrast >= 4.5f, "$name text must meet 4.5:1; was $contrast")
    }
}
