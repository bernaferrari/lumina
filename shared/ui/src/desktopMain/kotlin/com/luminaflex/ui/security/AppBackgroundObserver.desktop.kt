package com.luminaflex.ui.security

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo

@Composable
actual fun ObserveAppBackground(onBackground: () -> Unit) {
    val isWindowFocused = LocalWindowInfo.current.isWindowFocused
    val currentOnBackground = rememberUpdatedState(onBackground)
    var wasFocused by remember { mutableStateOf(isWindowFocused) }
    LaunchedEffect(isWindowFocused) {
        if (wasFocused && !isWindowFocused) currentOnBackground.value()
        wasFocused = isWindowFocused
    }
}
