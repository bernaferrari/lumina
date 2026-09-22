package com.luminaflex.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf

enum class OmarchyWallpaper { Miasma, Nord, Hackerman }

val LocalOmarchyWallpaper = staticCompositionLocalOf { OmarchyWallpaper.Miasma }

internal fun omarchyWallpaperForAccent(accent: String): OmarchyWallpaper = when (accent.removePrefix("omarchy:")) {
    "nord" -> OmarchyWallpaper.Nord
    "hackerman" -> OmarchyWallpaper.Hackerman
    else -> OmarchyWallpaper.Miasma
}

data class LuminaExpressiveTokens(
    val gradientPrimary: androidx.compose.ui.graphics.Color,
    val gradientSecondary: androidx.compose.ui.graphics.Color,
    val gradientTertiary: androidx.compose.ui.graphics.Color,
    val glowPrimary: androidx.compose.ui.graphics.Color,
)

val LocalLuminaExpressiveTokens =
    staticCompositionLocalOf {
        LuminaExpressiveTokens(
            gradientPrimary = LuminaPalette.AuroraCyan,
            gradientSecondary = LuminaPalette.AuroraViolet,
            gradientTertiary = LuminaPalette.AuroraMagenta,
            glowPrimary = LuminaPalette.AuroraCyan.copy(alpha = 0.35f),
        )
    }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = true,
    colorSchemeOverride: ColorScheme? = null,
    content: @Composable () -> Unit,
) {
    val colorScheme =
        colorSchemeOverride
            ?: if (dynamicColor) {
                rememberLuminaDynamicColorScheme(darkTheme)
            } else if (darkTheme) {
                LuminaDarkColorScheme
            } else {
                LuminaLightColorScheme
            }
    val tokens = LuminaExpressiveTokens(
        gradientPrimary = colorScheme.primary,
        gradientSecondary = colorScheme.secondary,
        gradientTertiary = colorScheme.tertiary,
        glowPrimary = colorScheme.primary.copy(alpha = if (darkTheme) 0.4f else 0.22f),
    )

    CompositionLocalProvider(
        LocalLuminaExpressiveTokens provides tokens,
        LocalContentColor provides colorScheme.onBackground,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = omarchyTypography(omarchyFontFamily()),
            shapes = LuminaExpressiveShapes,
            content = content,
        )
    }
}
