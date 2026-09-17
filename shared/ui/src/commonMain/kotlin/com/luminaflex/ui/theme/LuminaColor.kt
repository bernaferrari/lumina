package com.luminaflex.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color

internal object LuminaPalette {
    val AuroraCyan = Color(0xFF7AA2F7)
    val AuroraBlue = Color(0xFF5277C3)
    val AuroraViolet = Color(0xFF8B5CF6)
    val AuroraMagenta = Color(0xFFD946EF)
    val AuroraMint = Color(0xFF2DD4BF)

    val Ink950 = Color(0xFF14151E)
    val Ink900 = Color(0xFF1A1B26)
    val Ink800 = Color(0xFF24283B)
    val Ink700 = Color(0xFF51566B)
    val Mist50 = Color(0xFFF6F5F1)
    val Mist100 = Color(0xFFEFEEE9)
}

internal val LuminaLightColorScheme =
    lightColorScheme(
        primary = Color(0xFF365C9C),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFE0E5ED),
        onPrimaryContainer = Color(0xFF172A4C),
        secondary = Color(0xFF5B4BB7),
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFE3E2E9),
        onSecondaryContainer = Color(0xFF1A0F4A),
        tertiary = Color(0xFF9B2D6E),
        onTertiary = Color.White,
        tertiaryContainer = Color(0xFFECE1E6),
        onTertiaryContainer = Color(0xFF3D0028),
        background = LuminaPalette.Mist50,
        onBackground = LuminaPalette.Ink900,
        surface = Color.White,
        onSurface = LuminaPalette.Ink900,
        surfaceVariant = LuminaPalette.Mist100,
        onSurfaceVariant = LuminaPalette.Ink700,
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF0EFEB),
        surfaceContainer = Color(0xFFECEBE7),
        surfaceContainerHigh = Color(0xFFE4E5E4),
        surfaceContainerHighest = Color(0xFFDDDFE0),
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
        onPrimary = Color(0xFF192B50),
        primaryContainer = Color(0xFF292E42),
        onPrimaryContainer = Color(0xFFE0E5ED),
        secondary = Color(0xFFCDBEFF),
        onSecondary = Color(0xFF2F1F6B),
        secondaryContainer = Color(0xFF292E42),
        onSecondaryContainer = Color(0xFFE3E2E9),
        tertiary = Color(0xFFFFB0D2),
        onTertiary = Color(0xFF5F123F),
        tertiaryContainer = Color(0xFF292E42),
        onTertiaryContainer = Color(0xFFECE1E6),
        background = LuminaPalette.Ink950,
        onBackground = Color(0xFFC0CAF5),
        surface = LuminaPalette.Ink900,
        onSurface = Color(0xFFC0CAF5),
        surfaceVariant = LuminaPalette.Ink800,
        onSurfaceVariant = Color(0xFFA9B1D6),
        surfaceContainerLowest = LuminaPalette.Ink950,
        surfaceContainerLow = Color(0xFF1A1B26),
        surfaceContainer = Color(0xFF202230),
        surfaceContainerHigh = Color(0xFF272A3B),
        surfaceContainerHighest = Color(0xFF303449),
        outline = Color(0xFF8189A3),
        outlineVariant = Color(0xFF3C4157),
        inverseSurface = Color(0xFFC0CAF5),
        inverseOnSurface = LuminaPalette.Ink900,
        inversePrimary = Color(0xFF365C9C),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF93000A),
        onErrorContainer = Color(0xFFFFDAD6),
    )
