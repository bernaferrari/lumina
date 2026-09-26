package com.lumina.ui.components.session

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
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
