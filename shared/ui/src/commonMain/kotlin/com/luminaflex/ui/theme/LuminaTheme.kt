package com.luminaflex.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf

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
    val tokens =
        if (darkTheme) {
            LuminaExpressiveTokens(
                gradientPrimary = LuminaPalette.AuroraCyan,
                gradientSecondary = LuminaPalette.AuroraViolet,
                gradientTertiary = LuminaPalette.AuroraMagenta,
                glowPrimary = LuminaPalette.AuroraCyan.copy(alpha = 0.4f),
            )
        } else {
            LuminaExpressiveTokens(
                gradientPrimary = LuminaPalette.AuroraBlue,
                gradientSecondary = LuminaPalette.AuroraViolet,
                gradientTertiary = LuminaPalette.AuroraMagenta,
                glowPrimary = LuminaPalette.AuroraBlue.copy(alpha = 0.22f),
            )
        }

    CompositionLocalProvider(LocalLuminaExpressiveTokens provides tokens) {
        MaterialExpressiveTheme(
            colorScheme = colorScheme,
            motionScheme = MotionScheme.expressive(),
            typography = LuminaExpressiveTypography,
            shapes = LuminaExpressiveShapes,
            content = content,
        )
    }
}
