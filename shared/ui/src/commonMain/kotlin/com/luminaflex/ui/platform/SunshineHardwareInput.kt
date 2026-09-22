package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.luminaflex.engine.sunshine.SunshineInputEvent

/** Hardware input belongs to the focused remote surface, never the surrounding tools. */
@Composable
expect fun Modifier.sunshineHardwareInput(enabled: Boolean, targetKey: Any?, onInput: (SunshineInputEvent) -> Unit): Modifier
