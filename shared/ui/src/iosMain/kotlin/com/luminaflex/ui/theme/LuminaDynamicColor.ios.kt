package com.luminaflex.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

@Composable
actual fun rememberLuminaDynamicColorScheme(darkTheme: Boolean, accent: String): ColorScheme = luminaSeedColorScheme(darkTheme, accent)
