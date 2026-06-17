package com.luminaflex.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

@Composable
expect fun rememberLuminaDynamicColorScheme(darkTheme: Boolean): ColorScheme?