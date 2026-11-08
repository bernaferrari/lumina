package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf

/** Explicit app preference supplements system accessibility settings on every platform. */
internal val LocalReduceMotion = staticCompositionLocalOf { false }
internal val LocalSystemReduceMotion = staticCompositionLocalOf<Boolean?> { null }

@Composable
internal fun reducedMotionRequested(): Boolean =
    LocalReduceMotion.current || (LocalSystemReduceMotion.current ?: systemReducedMotionRequested())

@Composable
internal expect fun systemReducedMotionRequested(): Boolean
