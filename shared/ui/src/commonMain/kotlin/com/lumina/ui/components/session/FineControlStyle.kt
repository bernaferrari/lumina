package com.lumina.ui.components.session

import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** The app's monospace type at compact sizes, so the companion reads as part of Lumina. */
@androidx.compose.runtime.Composable
internal fun fineControlTypography(): Typography {
    val mono = com.lumina.ui.theme.omarchyFontFamily()
    fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
        TextStyle(fontFamily = mono, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight)
    return Typography(
        titleLarge = style(22, 28),
        titleMedium = style(15, 20),
        titleSmall = style(13, 18),
        bodyLarge = style(15, 22),
        bodyMedium = style(13, 19),
        bodySmall = style(12, 17),
        labelLarge = style(12, 17),
        labelMedium = style(11, 16),
        labelSmall = style(10, 15),
    )
}

/** Host colors remain recognizable while chrome, canvas and controls have clear depth. */
internal fun fineControlColorScheme(theme: CompanionThemeColors): androidx.compose.material3.ColorScheme {
    val bg = theme.background
    val fg = theme.foreground
    // Preserve the host's light/dark text direction, including midtone themes
    // where either black or white can be readable on the original background.
    val dark = fg.luminance() > bg.luminance()
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val contrastEnd = if (dark) Color.White else Color.Black
    // A midtone canvas has little contrast headroom. Reduce elevation contrast
    // rather than producing a surface on which even black/white text fails AA.
    val surfaceScale = (100 downTo 0).first { step ->
        companionContrastRatio(lerp(bg, fg, .10f * step / 100f), contrastEnd) >= 4.5f
    } / 100f
    fun surface(amount: Float) = lerp(bg, fg, amount * surfaceScale)
    val raised = surface(.10f)
    fun readable(color: Color): Color = (0..100).asSequence().map { lerp(color, contrastEnd, it / 100f) }
        .firstOrNull { companionContrastRatio(raised, it) >= 4.5f && companionContrastRatio(bg, it) >= 4.5f }
        ?: contrastEnd
    val text = readable(fg)
    val muted = readable(lerp(bg, fg, .72f))
    val accent = readable(theme.accent)
    return base.copy(
        primary = accent, onPrimary = bg,
        primaryContainer = raised, onPrimaryContainer = text,
        secondary = accent, onSecondary = bg, secondaryContainer = surface(.08f), onSecondaryContainer = text,
        tertiary = accent, onTertiary = bg,
        background = bg, onBackground = text,
        surface = surface(.025f), onSurface = text, onSurfaceVariant = muted,
        surfaceContainerLowest = bg, surfaceContainerLow = surface(.025f), surfaceContainer = surface(.045f),
        surfaceContainerHigh = surface(.075f), surfaceContainerHighest = raised, surfaceTint = accent,
        outline = surface(.40f), outlineVariant = surface(.14f),
        error = readable(base.error), onError = bg,
    )
}
