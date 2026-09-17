package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Applies the companion surface to system bars where the platform exposes them. */
@Composable
expect fun CompanionSystemBars(background: Color, darkIcons: Boolean)
