package com.lumina.ui.platform

import androidx.compose.runtime.Composable

/** Desktop has no system-wide reduced-motion setting to read. */
@Composable
internal actual fun reducedMotionRequested(): Boolean = false
