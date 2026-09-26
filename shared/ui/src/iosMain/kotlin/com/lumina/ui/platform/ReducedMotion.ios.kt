package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import platform.UIKit.UIAccessibilityIsReduceMotionEnabled

/** Honor the iOS Reduce Motion setting. */
@Composable
internal actual fun reducedMotionRequested(): Boolean = UIAccessibilityIsReduceMotionEnabled()
