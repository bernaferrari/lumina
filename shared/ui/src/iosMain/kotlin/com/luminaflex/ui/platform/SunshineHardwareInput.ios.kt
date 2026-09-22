package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.luminaflex.engine.sunshine.SunshineInputEvent

@Composable
actual fun Modifier.sunshineHardwareInput(enabled: Boolean, targetKey: Any?, onInput: (SunshineInputEvent) -> Unit): Modifier = this
