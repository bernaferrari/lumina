package com.luminaflex.ui.components.session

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

/** Sans for window identities; monospace only for compact operational metadata. */
internal val FineControlTypography = Typography(
    titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 25.sp, lineHeight = 30.sp, fontWeight = FontWeight.Medium),
    titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
    titleSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 16.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 17.sp),
    labelLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelMedium = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 10.sp, lineHeight = 15.sp),
)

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
