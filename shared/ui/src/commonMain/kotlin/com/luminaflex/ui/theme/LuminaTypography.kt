package com.luminaflex.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Material 3 Expressive type scale — larger display, emphasized headlines, readable body. */
internal val LuminaExpressiveTypography =
    Typography(
        displayLarge =
        TextStyle(
            fontSize = 57.sp,
            lineHeight = 64.sp,
            fontWeight = FontWeight.Normal,
            letterSpacing = (-0.25).sp,
        ),
        displayMedium =
        TextStyle(
            fontSize = 45.sp,
            lineHeight = 52.sp,
            fontWeight = FontWeight.Normal,
            letterSpacing = 0.sp,
        ),
        displaySmall =
        TextStyle(
            fontSize = 36.sp,
            lineHeight = 44.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        ),
        headlineLarge =
        TextStyle(
            fontSize = 32.sp,
            lineHeight = 38.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        ),
        headlineMedium =
        TextStyle(
            fontSize = 28.sp,
            lineHeight = 36.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        ),
        headlineSmall =
        TextStyle(
            fontSize = 24.sp,
            lineHeight = 32.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        ),
        titleLarge =
        TextStyle(
            fontSize = 22.sp,
            lineHeight = 28.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.sp,
        ),
        titleMedium =
        TextStyle(
            fontSize = 16.sp,
            lineHeight = 24.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.15.sp,
        ),
        titleSmall =
        TextStyle(
            fontSize = 14.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.1.sp,
        ),
        bodyLarge =
        TextStyle(
            fontSize = 16.sp,
            lineHeight = 24.sp,
            fontWeight = FontWeight.Normal,
            letterSpacing = 0.1.sp,
        ),
        bodyMedium =
        TextStyle(
            fontSize = 14.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.Normal,
            letterSpacing = 0.25.sp,
        ),
        bodySmall =
        TextStyle(
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Normal,
            letterSpacing = 0.1.sp,
        ),
        labelLarge =
        TextStyle(
            fontSize = 14.sp,
            lineHeight = 20.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.1.sp,
        ),
        labelMedium =
        TextStyle(
            fontSize = 12.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.1.sp,
        ),
        labelSmall =
        TextStyle(
            fontSize = 11.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.1.sp,
        ),
    )

internal fun omarchyTypography(family: androidx.compose.ui.text.font.FontFamily) = LuminaExpressiveTypography.run {
    copy(
        displayLarge = displayLarge.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        displayMedium = displayMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        displaySmall = displaySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        headlineLarge = headlineLarge.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        headlineMedium = headlineMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        headlineSmall = headlineSmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        titleLarge = titleLarge.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        titleMedium = titleMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        titleSmall = titleSmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        bodyLarge = bodyLarge.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        bodyMedium = bodyMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        bodySmall = bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        labelLarge = labelLarge.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        labelMedium = labelMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.SansSerif),
        labelSmall = labelSmall.copy(fontFamily = family),
    )
}
