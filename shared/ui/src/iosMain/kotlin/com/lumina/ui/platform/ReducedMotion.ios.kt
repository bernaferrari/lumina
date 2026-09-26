package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import platform.UIKit.UIAccessibility

/** Honor the iOS Reduce Motion setting. */
@Composable
internal actual fun reducedMotionRequested(): Boolean = UIAccessibility.isReduceMotionEnabled
