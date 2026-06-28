package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable

/**
 * Discrete haptic cues fired by the remote-desktop canvas and controls.
 *
 * Each value maps to a platform-appropriate effect (or a no-op where the
 * platform has no haptic engine, e.g. desktop).
 */
enum class LuminaHapticType {
    /** Light confirmation tick on a tap / left-click. */
    Tap,

    /** Felt when a pan or scroll reaches a viewport boundary. */
    EdgePan,

    /** Stronger pulse for a long-press (right-click). */
    LongPress,

    /** Click when pinch-zoom settles onto a snap point. */
    ZoomSnap,
}

/**
 * Abstraction over platform haptic feedback so common UI code can fire cues
 * without touching platform APIs.
 */
interface LuminaHapticFeedback {
    fun perform(type: LuminaHapticType)
}

/**
 * No-op implementation for platforms without a usable haptic engine.
 * Used by desktop (and iOS until a native generator is wired in).
 */
object NoOpLuminaHaptics : LuminaHapticFeedback {
    override fun perform(type: LuminaHapticType) = Unit
}

/**
 * Returns a [LuminaHapticFeedback] bound to the current platform.
 *
 * Android maps each cue to [android.view.HapticFeedbackConstants] via the
 * current [android.view.View]; desktop and iOS currently return a no-op.
 */
@Composable
expect fun rememberLuminaHaptics(): LuminaHapticFeedback
