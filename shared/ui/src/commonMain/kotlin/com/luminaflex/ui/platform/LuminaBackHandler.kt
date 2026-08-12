package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
expect fun LuminaBackHandler(enabled: Boolean = true, onBack: () -> Unit)

expect fun Modifier.luminaPlatformBackShortcuts(enabled: Boolean, escapeNavigatesBack: Boolean = true, onBack: () -> Unit): Modifier
