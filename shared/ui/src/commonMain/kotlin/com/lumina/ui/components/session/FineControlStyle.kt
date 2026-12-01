package com.lumina.ui.components.session

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp

/**
 * The compact density of Lumina's type scale, for the companion remote where a phone shows a
 * whole desktop's controls at once: each role one step (1–2sp) smaller than the app scale.
 *
 * Only sizes change. Family, weight and every role not listed come from the app's own
 * typography, so a button label in the session is as bold as one on Home and a headline
 * never falls back to the platform font.
 */
@androidx.compose.runtime.Composable
internal fun fineControlTypography(): Typography {
    val base = MaterialTheme.typography
    fun TextStyle.at(size: Int, line: Int) = copy(fontSize = size.sp, lineHeight = line.sp)
    return base.copy(
        titleLarge = base.titleLarge.at(22, 28),
        titleMedium = base.titleMedium.at(15, 20),
        titleSmall = base.titleSmall.at(13, 18),
        bodyLarge = base.bodyLarge.at(15, 22),
        bodyMedium = base.bodyMedium.at(13, 19),
        bodySmall = base.bodySmall.at(12, 17),
        labelLarge = base.labelLarge.at(12, 17),
        labelMedium = base.labelMedium.at(11, 16),
        labelSmall = base.labelSmall.at(10, 15),
    )
}
