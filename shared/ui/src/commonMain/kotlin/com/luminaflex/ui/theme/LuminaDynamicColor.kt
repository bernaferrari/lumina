package com.luminaflex.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import com.materialkolor.rememberDynamicColorScheme

/**
 * Brand seed used for wallpaper-independent Material You generation.
 * Derived from Lumina's cobalt-blue anchor. A vibrant tonal palette keeps that
 * anchor in the primary role while Material Expressive supplies the shape,
 * typography, motion, and component treatment.
 */
internal val LuminaBrandSeed: Color
    get() = LuminaPalette.AuroraBlue

internal fun luminaAccentSeed(accent: String): Color = when (accent) {
    "omarchy" -> Color(0xFF7AA2F7)
    "cobalt" -> Color(0xFF5277E8)
    "cyan" -> Color(0xFF008FAD)
    "violet" -> Color(0xFF7259E8)
    "teal" -> Color(0xFF008A83)
    "green" -> Color(0xFF3D8B5C)
    "amber" -> Color(0xFFB67800)
    "orange" -> Color(0xFFC45B28)
    "rose" -> Color(0xFFB64A6A)
    else -> LuminaBrandSeed
}

/** Whether this platform can supply a real wallpaper-derived Material color scheme. */
internal expect fun supportsDynamicAccent(): Boolean

/**
 * A Material 3 [ColorScheme] generated from [LuminaBrandSeed] via material-kolor.
 *
 * This is pure color math (Material You tonal-palette algorithms ported to KMP)
 * with no dependency on a platform wallpaper API. It is the source of dynamic
 * color everywhere the OS cannot supply wallpaper-derived colors:
 * Android < 12, desktop and iOS.
 */
@Composable
fun luminaSeedColorScheme(darkTheme: Boolean, accent: String = "dynamic"): ColorScheme {
    omarchyWebsiteTheme(accent)?.let { return it.colorScheme() }
    if (accent == "omarchy") return defaultOmarchyWebsiteTheme(darkTheme).colorScheme()
    return rememberDynamicColorScheme(
        seedColor = luminaAccentSeed(accent),
        isDark = darkTheme,
        style = PaletteStyle.TonalSpot,
    )
}

/**
 * Dynamic Material You color scheme for the current platform.
 *
 * - Android 12+: the real system wallpaper-derived scheme.
 * - Android < 12 / desktop / iOS: a brand-seed-derived scheme.
 *
 * Never returns `null` — material-kolor always yields a scheme from the seed,
 * so the app gets consistent dynamic color on every target.
 */
@Composable
expect fun rememberLuminaDynamicColorScheme(darkTheme: Boolean, accent: String = "dynamic"): ColorScheme
