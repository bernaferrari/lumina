package com.luminaflex.ui.platform

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.luminance

@Composable
actual fun PlatformChrome() {
    val background = MaterialTheme.colorScheme.background
    CompanionSystemBars(background = background, darkIcons = background.luminance() > 0.5f)
}
