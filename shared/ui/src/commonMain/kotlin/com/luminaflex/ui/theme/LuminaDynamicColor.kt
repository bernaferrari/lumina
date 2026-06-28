package com.luminaflex.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import com.materialkolor.rememberDynamicColorScheme

/**
 * Brand seed used for wallpaper-independent Material You generation.
 * Derived from the Lumina "Aurora" cyan so the generated tonal palettes
 * stay on-brand regardless of the host platform.
 */
internal val LuminaBrandSeed: Color
    get() = LuminaPalette.AuroraCyan

/**
 * A Material 3 [ColorScheme] generated from [LuminaBrandSeed] via material-kolor.
 *
 * This is pure color math (Material You tonal-palette algorithms ported to KMP)
 * with no dependency on a platform wallpaper API. It is the source of dynamic
 * color everywhere the OS cannot supply wallpaper-derived colors:
 * Android < 12, desktop and iOS.
 */
@Composable
fun luminaSeedColorScheme(darkTheme: Boolean): ColorScheme =
    rememberDynamicColorScheme(
        seedColor = LuminaBrandSeed,
        isDark = darkTheme,
        style = PaletteStyle.TonalSpot,
    )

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
expect fun rememberLuminaDynamicColorScheme(darkTheme: Boolean): ColorScheme
