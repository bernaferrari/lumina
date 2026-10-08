package com.lumina.ui.theme

import androidx.compose.runtime.Composable

/**
 * The Omarchy theme of the computer Lumina itself runs on, kept current as the
 * user runs `omarchy-theme-set`. Null where the platform has no Omarchy theme;
 * the automatic appearance then follows the system's light and dark mode.
 */
@Composable
internal expect fun rememberLocalOmarchyTheme(): OmarchyWebsiteTheme?

/** True for the default appearance: no theme picked, no mode forced. */
internal fun isAutomaticAppearance(accent: String, mode: String): Boolean = accent == "omarchy" && mode == "system"

/**
 * Reads Omarchy's `colors.toml` (`key = "#rrggbb"` lines). [fallbackName] is used
 * when the file carries no name, e.g. from `theme.name` or the theme directory.
 */
internal fun parseOmarchyColors(text: String, fallbackName: String?): OmarchyWebsiteTheme? {
    fun value(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        text.lineSequence().firstNotNullOfOrNull { line ->
            val (left, right) = line.split('=', limit = 2).takeIf { it.size == 2 } ?: return@firstNotNullOfOrNull null
            right.trim().trim('"', '\'')
                .takeIf { left.trim() == key && it.isNotEmpty() }
        }
    }
    return hostOmarchyTheme(
        value("name") ?: fallbackName,
        value("background", "background_color"),
        value("foreground", "foreground_color"),
        value("accent", "accent_color"),
    )
}
