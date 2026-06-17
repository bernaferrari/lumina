package com.luminaflex.ui.platform

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
actual fun rememberLuminaSafePadding(): PaddingValues =
    WindowInsets.safeDrawing.asPaddingValues()

@Composable
actual fun Modifier.luminaSafeDrawingPadding(): Modifier =
    windowInsetsPadding(WindowInsets.safeDrawing)