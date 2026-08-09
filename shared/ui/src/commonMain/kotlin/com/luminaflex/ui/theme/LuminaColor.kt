package com.luminaflex.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

internal object LuminaPalette {
    val AuroraCyan = Color(0xFF00C2FF)
    val AuroraBlue = Color(0xFF3B82F6)
    val AuroraViolet = Color(0xFF8B5CF6)
    val AuroraMagenta = Color(0xFFD946EF)
    val AuroraMint = Color(0xFF2DD4BF)

    val Ink950 = Color(0xFF020617)
    val Ink900 = Color(0xFF0F172A)
    val Ink800 = Color(0xFF1E293B)
    val Ink700 = Color(0xFF334155)
    val Mist50 = Color(0xFFF8FAFC)
    val Mist100 = Color(0xFFF1F5F9)
}

internal val LuminaLightColorScheme =
    lightColorScheme(
        primary = Color(0xFF005C8A),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFB8EAFF),
        onPrimaryContainer = Color(0xFF001E2F),
        secondary = Color(0xFF5B4BB7),
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFE8DEFF),
        onSecondaryContainer = Color(0xFF1A0F4A),
        tertiary = Color(0xFF9B2D6E),
        onTertiary = Color.White,
        tertiaryContainer = Color(0xFFFFD8EB),
        onTertiaryContainer = Color(0xFF3D0028),
        background = LuminaPalette.Mist50,
        onBackground = LuminaPalette.Ink900,
        surface = Color.White,
        onSurface = LuminaPalette.Ink900,
        surfaceVariant = LuminaPalette.Mist100,
        onSurfaceVariant = LuminaPalette.Ink700,
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF1F7FC),
        surfaceContainer = Color(0xFFE8F1F8),
        surfaceContainerHigh = Color(0xFFDCE9F3),
        surfaceContainerHighest = Color(0xFFD0E2EE),
        outline = Color(0xFF8A9AAB),
        outlineVariant = Color(0xFFC5D0DC),
        inverseSurface = LuminaPalette.Ink900,
        inverseOnSurface = LuminaPalette.Mist50,
        inversePrimary = LuminaPalette.AuroraCyan,
        error = Color(0xFFBA1A1A),
        onError = Color.White,
        errorContainer = Color(0xFFFFDAD6),
        onErrorContainer = Color(0xFF410002),
    )

internal val LuminaDarkColorScheme =
    darkColorScheme(
        primary = LuminaPalette.AuroraCyan,
        onPrimary = Color(0xFF00344D),
        primaryContainer = Color(0xFF004C6D),
        onPrimaryContainer = Color(0xFFB8EAFF),
        secondary = Color(0xFFCDBEFF),
        onSecondary = Color(0xFF2F1F6B),
        secondaryContainer = Color(0xFF473883),
        onSecondaryContainer = Color(0xFFE8DEFF),
        tertiary = Color(0xFFFFB0D2),
        onTertiary = Color(0xFF5F123F),
        tertiaryContainer = Color(0xFF7D2957),
        onTertiaryContainer = Color(0xFFFFD8EB),
        background = LuminaPalette.Ink950,
        onBackground = Color(0xFFE2E8F0),
        surface = LuminaPalette.Ink900,
        onSurface = Color(0xFFE2E8F0),
        surfaceVariant = LuminaPalette.Ink800,
        onSurfaceVariant = Color(0xFFB8C5D6),
        surfaceContainerLowest = LuminaPalette.Ink950,
        surfaceContainerLow = Color(0xFF0B1628),
        surfaceContainer = Color(0xFF121F33),
        surfaceContainerHigh = Color(0xFF1A2940),
        surfaceContainerHighest = Color(0xFF22324C),
        outline = Color(0xFF5C6B7E),
        outlineVariant = Color(0xFF3D4D61),
        inverseSurface = Color(0xFFE2E8F0),
        inverseOnSurface = LuminaPalette.Ink900,
        inversePrimary = Color(0xFF005C8A),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
    )
