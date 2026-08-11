package com.luminaflex.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable

internal actual fun supportsDynamicAccent(): Boolean = false

@Composable
actual fun rememberLuminaDynamicColorScheme(darkTheme: Boolean, accent: String): ColorScheme = luminaSeedColorScheme(darkTheme, accent)
