@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.Dispatch.dispatch_get_main_queue
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackGeneratorStyle
import platform.UIKit.UISelectionFeedbackGenerator

@Composable
actual fun rememberLuminaHaptics(): LuminaHapticFeedback = remember { IosLuminaHaptics() }

/**
 * UIKit generators, always fired on the main queue as UIKit requires. A fresh generator
 * per cue matches the Android actual's one-shot `performHapticFeedback` (no prepare/reuse).
 *
 * Cue mapping: Tap is a light impact; EdgePan (a boundary hit) a medium impact; LongPress
 * a heavy impact; ZoomSnap — the tick of landing on a snap point — a selection change.
 * The notification generator is not used: no cue here means success/warning.
 */
private class IosLuminaHaptics : LuminaHapticFeedback {
    override fun perform(type: LuminaHapticType) {
        when (type) {
            LuminaHapticType.Tap -> impact(UIImpactFeedbackGeneratorStyle.light)
            LuminaHapticType.EdgePan -> impact(UIImpactFeedbackGeneratorStyle.medium)
            LuminaHapticType.LongPress -> impact(UIImpactFeedbackGeneratorStyle.heavy)
            LuminaHapticType.ZoomSnap -> dispatch_get_main_queue().async {
                UISelectionFeedbackGenerator().selectionChanged()
            }
        }
    }

    private fun impact(style: UIImpactFeedbackGeneratorStyle) {
        dispatch_get_main_queue().async {
            UIImpactFeedbackGenerator(style = style).impactOccurred()
        }
    }
}
