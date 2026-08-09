package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
expect fun rememberLuminaSafePadding(): PaddingValues

@Composable
expect fun Modifier.luminaSafeDrawingPadding(): Modifier
