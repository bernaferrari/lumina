package com.lumina.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance

/** Palette values from https://omarchy.org, inspected 2026-09-17.
 * Themes own their light/dark appearance. Small accent text is adjusted only
 * when the website's brand color would fail 4.5:1 on the mobile canvas.
 */
data class OmarchyWebsiteTheme(
    val id: String,
    val name: String,
    val dark: Boolean,
    val background: Color,
    val foreground: Color,
    val accent: Color,
    val surface: Color,
    val raised: Color,
    val muted: Color,
    val border: Color,
    val selection: Color,
) {
    fun colorScheme(): ColorScheme {
        val base = if (dark) darkColorScheme() else lightColorScheme()
        val controlSurfaces = listOf(background, surface, raised)
        val readableAccent = readableOn(accent, controlSurfaces, foreground)
        val readableMuted = readableOn(muted, controlSurfaces, foreground)
        val controlOutline = readableOn(border, controlSurfaces, foreground, minimumContrast = 3f)
        val ink = if (contrastRatio(Color.Black, readableAccent) >= contrastRatio(Color.White, readableAccent)) Color.Black else Color.White
        return base.copy(
            primary = readableAccent, onPrimary = ink,
            primaryContainer = selection, onPrimaryContainer = readableOn(foreground, selection, if (dark) Color.White else Color.Black),
            secondary = readableMuted, onSecondary = background,
            secondaryContainer = selection, onSecondaryContainer = foreground,
            tertiary = readableAccent, onTertiary = ink,
            tertiaryContainer = selection, onTertiaryContainer = foreground,
            background = background, onBackground = foreground,
            surface = background, onSurface = foreground,
            surfaceDim = background, surfaceBright = raised,
            surfaceVariant = surface, onSurfaceVariant = readableMuted,
            surfaceContainerLowest = background, surfaceContainerLow = surface,
            surfaceContainer = surface, surfaceContainerHigh = raised, surfaceContainerHighest = selection,
            surfaceTint = readableAccent,
            outline = controlOutline, outlineVariant = border,
            inverseSurface = foreground, inverseOnSurface = background,
            inversePrimary = background,
        )
    }
}

internal fun contrastRatio(first: Color, second: Color): Float {
    val a = first.luminance()
    val b = second.luminance()
    return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
}

private fun readableOn(color: Color, background: Color, fallback: Color): Color =
    readableOn(color, listOf(background), fallback)

/** Preserve each palette's hue while giving control boundaries and text their own contrast roles. */
private fun readableOn(color: Color, backgrounds: List<Color>, fallback: Color, minimumContrast: Float = 4.5f): Color {
    for (step in 0..100) {
        val candidate = lerp(color, fallback, step / 100f)
        if (backgrounds.all { contrastRatio(candidate, it) >= minimumContrast }) return candidate
    }
    return fallback
}

val omarchyWebsiteThemes: List<OmarchyWebsiteTheme> = listOf(
    OmarchyWebsiteTheme(
        "tokyo-night", "Tokyo Night", true,
        Color(
            0xFF1A1B26,
        ),
        Color(0xFFC0CAF5), Color(0xFF9ECE6A), Color(0xFF1F2230), Color(0xFF24283B), Color(0xFF8B93B8), Color(0xFF414868), Color(0xFF292E42),
    ),
    OmarchyWebsiteTheme(
        "white", "White", false,
        Color(
            0xFFFFFFFF,
        ),
        Color(0xFF000000), Color(0xFF6E6E6E), Color(0xFFFFFFFF), Color(0xFFF5F5F5), Color(0xFF4A4A4A), Color(0xFFC0C0C0), Color(0xFFC0C0C0),
    ),
    OmarchyWebsiteTheme(
        "catppuccin", "Catppuccin", true,
        Color(
            0xFF1E1E2E,
        ),
        Color(0xFFCDD6F4), Color(0xFF89B4FA), Color(0xFF282839), Color(0xFF313244), Color(0xFF9399B2), Color(0xFF585B70), Color(0xFF45475A),
    ),
    OmarchyWebsiteTheme(
        "gruvbox", "Gruvbox", true,
        Color(
            0xFF282828,
        ),
        Color(0xFFD4BE98), Color(0xFF7DAEA3), Color(0xFF32302F), Color(0xFF3C3836), Color(0xFFA89984), Color(0xFF665C54), Color(0xFF504945),
    ),
    OmarchyWebsiteTheme(
        "matte-black", "Matte Black", true,
        Color(
            0xFF121212,
        ),
        Color(0xFFEAEAEA), Color(0xFFE68E0D), Color(0xFF181818), Color(0xFF1E1E1E), Color(0xFF8A8A8A), Color(0xFF333333), Color(0xFF2A2A2A),
    ),
    OmarchyWebsiteTheme(
        "rose-pine", "Rosé Pine", false,
        Color(
            0xFFFAF4ED,
        ),
        Color(0xFF575279), Color(0xFF56949F), Color(0xFFFFFAF3), Color(0xFFEDE7E1), Color(0xFF676284), Color(0xFFCECACD), Color(0xFFDFDAD9),
    ),
    OmarchyWebsiteTheme(
        "catppuccin-latte", "Catppuccin Latte", false,
        Color(
            0xFFEFF1F5,
        ),
        Color(0xFF4C4F69), Color(0xFF1E66F5), Color(0xFFF8F9FB), Color(0xFFE3E4E8), Color(0xFF5C5F77), Color(0xFFACB0BE), Color(0xFFCCD0DA),
    ),
    OmarchyWebsiteTheme(
        "ethereal", "Ethereal", true,
        Color(
            0xFF060B1E,
        ),
        Color(0xFFFFCEAD), Color(0xFF7D82D9), Color(0xFF0C122C), Color(0xFF131A3A), Color(0xFFB6A6B2), Color(0xFF6D7DB6), Color(0xFF252E56),
    ),
    OmarchyWebsiteTheme(
        "everforest", "Everforest", true,
        Color(
            0xFF2D353B,
        ),
        Color(0xFFD3C6AA), Color(0xFF7FBBB3), Color(0xFF303A40), Color(0xFF343F44), Color(0xFF918F84), Color(0xFF475258), Color(0xFF3D484D),
    ),
    OmarchyWebsiteTheme(
        "flexoki-light", "Flexoki Light", false,
        Color(
            0xFFFFFCF0,
        ),
        Color(0xFF100F0F), Color(0xFF205EA6), Color(0xFFF9F6EA), Color(0xFFF2EFE4), Color(0xFF555450), Color(0xFFB7B5AC), Color(0xFFCECDC3),
    ),
    OmarchyWebsiteTheme(
        "hackerman", "Hackerman", true,
        Color(
            0xFF0B0C16,
        ),
        Color(0xFFDDF7FF), Color(0xFF82FB9C), Color(0xFF10121F), Color(0xFF151828), Color(0xFFA4B2CA), Color(0xFF2D3450), Color(0xFF1F253A),
    ),
    OmarchyWebsiteTheme(
        "kanagawa", "Kanagawa", true,
        Color(
            0xFF1F1F28,
        ),
        Color(0xFFDCD7BA), Color(0xFFDCD7BA), Color(0xFF202838), Color(0xFF223249), Color(0xFFA7A492), Color(0xFF54546D), Color(0xFF363646),
    ),
    OmarchyWebsiteTheme(
        "last-horizon", "Last Horizon", true,
        Color(
            0xFF0C0B0C,
        ),
        Color(0xFFFAFCFB), Color(0xFFB59790), Color(0xFF0C0B0C), Color(0xFF0C0B0C), Color(0xFFA9A5A6), Color(0xFF584E51), Color(0xFF584E51),
    ),
    OmarchyWebsiteTheme(
        "lumon", "Lumon", true,
        Color(
            0xFF16242D,
        ),
        Color(0xFFF2FCFF), Color(0xFF8BC9EB), Color(0xFF182836), Color(0xFF1B2D40), Color(0xFFA0C1D8), Color(0xFF304860), Color(0xFF243D56),
    ),
    OmarchyWebsiteTheme(
        "lupine", "Lupine", false,
        Color(
            0xFFFAFAFA,
        ),
        Color(0xFF000000), Color(0xFF3264EB), Color(0xFFFFFFFF), Color(0xFFECECEC), Color(0xFF484848), Color(0xFF9E9E9E), Color(0xFFD0D0D0),
    ),
    // The Just Connect study refines Miasma's app surfaces and contrast around its wallpaper.
    OmarchyWebsiteTheme(
        "miasma", "Miasma", true,
        Color(
            0xFF171C17,
        ),
        Color(0xFFE0E2D4), Color(0xFFBDCD8A), Color(0xFF181C17), Color(0xFF22271E), Color(0xFFA8AB9D), Color(0xFF454B35), Color(0xFF333A28),
    ),
    OmarchyWebsiteTheme(
        "nord", "Nord", true,
        Color(
            0xFF2E3440,
        ),
        Color(0xFFD8DEE9), Color(0xFF81A1C1), Color(0xFF343B49), Color(0xFF3B4252), Color(0xFF9FA7B4), Color(0xFF4C566A), Color(0xFF434C5E),
    ),
    OmarchyWebsiteTheme(
        "osaka-jade", "Osaka Jade", true,
        Color(
            0xFF111C18,
        ),
        Color(0xFFF7E8B2), Color(0xFF509475), Color(0xFF1A2A22), Color(0xFF23372B), Color(0xFF969978), Color(0xFF53685B), Color(0xFF32473B),
    ),
    OmarchyWebsiteTheme(
        "retro-82", "Retro 82", true,
        Color(
            0xFF05182E,
        ),
        Color(0xFFF6DCAC), Color(0xFFFAA968), Color(0xFF081E37), Color(0xFF0A2540), Color(0xFF9AB69B), Color(0xFF2A6B78), Color(0xFF134E5A),
    ),
    OmarchyWebsiteTheme(
        "ristretto", "Ristretto", true,
        Color(
            0xFF2C2525,
        ),
        Color(0xFFE6D9DB), Color(0xFFF38D70), Color(0xFF342A28), Color(0xFF3D2F2A), Color(0xFFACA1A2), Color(0xFF72696A), Color(0xFF403E41),
    ),
    OmarchyWebsiteTheme(
        "solitude", "Solitude", true,
        Color(
            0xFF101315,
        ),
        Color(0xFFCACCCC), Color(0xFF798186), Color(0xFF101315), Color(0xFF101315), Color(0xFF8A8D90), Color(0xFF4B4E55), Color(0xFF343D41),
    ),
    OmarchyWebsiteTheme(
        "vantablack", "Vantablack", true,
        Color(
            0xFF000000,
        ),
        Color(0xFFFFFFFF), Color(0xFF8D8D8D), Color(0xFF0D0D0D), Color(0xFF1A1A1A), Color(0xFFA8A8A8), Color(0xFF7A7A7A), Color(0xFF1A1A1A),
    ),
)

fun omarchyWebsiteTheme(accent: String): OmarchyWebsiteTheme? =
    if (accent.startsWith("omarchy:")) omarchyWebsiteThemes.firstOrNull { it.id == accent.removePrefix("omarchy:") } else null

internal fun defaultOmarchyWebsiteTheme(dark: Boolean): OmarchyWebsiteTheme =
    omarchyWebsiteThemes.first { it.id == if (dark) "tokyo-night" else "flexoki-light" }

/**
 * The Lumina theme for a host's Omarchy theme, so a session looks like the computer it
 * controls. A theme Lumina ships (matched by name) uses its full palette; any other
 * theme is derived from the host's background, foreground and accent. Returns null when
 * the colors are missing or unreadable, and the app keeps its own theme.
 */
fun hostOmarchyTheme(name: String?, background: String?, foreground: String?, accent: String?): OmarchyWebsiteTheme? {
    val slug = name.orEmpty().trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
    omarchyWebsiteThemes.firstOrNull { it.id == slug || it.name.equals(name?.trim(), ignoreCase = true) }?.let { return it }
    val bg = parseThemeHex(background) ?: return null
    val fg = parseThemeHex(foreground) ?: return null
    val ac = parseThemeHex(accent) ?: return null
    if (contrastRatio(bg, fg) < 4.5f) return null
    return OmarchyWebsiteTheme(
        id = "host:$slug",
        name = name?.trim().orEmpty().ifEmpty { "Host theme" },
        dark = bg.luminance() < 0.5f,
        background = bg,
        foreground = fg,
        accent = ac,
        surface = lerp(bg, fg, 0.05f),
        raised = lerp(bg, fg, 0.09f),
        muted = lerp(fg, bg, 0.38f),
        border = lerp(bg, fg, 0.2f),
        selection = lerp(bg, ac, 0.22f),
    )
}

private fun parseThemeHex(value: String?): Color? {
    val hex = value?.trim()?.removePrefix("#") ?: return null
    if (hex.length != 6 || hex.any { it !in "0123456789abcdefABCDEF" }) return null
    return Color(0xFF000000 or hex.toLong(16))
}
