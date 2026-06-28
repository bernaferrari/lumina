package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable

@Composable
actual fun rememberLuminaHaptics(): LuminaHapticFeedback = NoOpLuminaHaptics
