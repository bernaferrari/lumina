package com.lumina.ui.platform

import androidx.compose.runtime.Composable

/**
 * True when the user asked the system to minimize motion — Android's animator
 * duration scale at zero, iOS and macOS Reduce Motion. Platforms without such a signal
 * report false; motion-sensitive surfaces then animate as usual.
 */
@Composable
internal expect fun reducedMotionRequested(): Boolean
