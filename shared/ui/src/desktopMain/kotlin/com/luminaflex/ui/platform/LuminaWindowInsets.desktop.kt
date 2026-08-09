package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
actual fun rememberLuminaSafePadding(): PaddingValues = PaddingValues()

@Composable
actual fun Modifier.luminaSafeDrawingPadding(): Modifier = this
