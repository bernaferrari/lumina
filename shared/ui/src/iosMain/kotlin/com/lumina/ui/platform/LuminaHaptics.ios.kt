@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UISelectionFeedbackGenerator

@Composable
actual fun rememberLuminaHaptics(): LuminaHapticFeedback = remember { IosLuminaHaptics() }

/**
 * UIKit generators, always fired on the main queue as UIKit requires. A fresh generator
 * per cue matches the Android actual's one-shot `performHapticFeedback` (no prepare/reuse).
 *
 * The ObjC enum is `UIImpactFeedbackStyle` (constants `UIImpactFeedbackStyleLight` …);
 * Kotlin/Native exposes the constants on the enum class. Main-queue delivery uses
 * `NSOperationQueue.mainQueue` (the cinterop `Dispatch` library is unavailable here).
 *
 * Cue mapping: Tap is a light impact; EdgePan (a boundary hit) a medium impact; LongPress
 * a heavy impact; ZoomSnap — the tick of landing on a snap point — a selection change.
 */
private class IosLuminaHaptics : LuminaHapticFeedback {
    override fun perform(type: LuminaHapticType) {
        when (type) {
            LuminaHapticType.Tap -> impact(UIImpactFeedbackStyle.UIImpactFeedbackStyleLight)
            LuminaHapticType.EdgePan -> impact(UIImpactFeedbackStyle.UIImpactFeedbackStyleMedium)
            LuminaHapticType.LongPress -> impact(UIImpactFeedbackStyle.UIImpactFeedbackStyleHeavy)
            LuminaHapticType.ZoomSnap -> NSOperationQueue.mainQueue.addOperationWithBlock {
                UISelectionFeedbackGenerator().selectionChanged()
            }
        }
    }

    private fun impact(style: UIImpactFeedbackStyle) {
        NSOperationQueue.mainQueue.addOperationWithBlock {
            UIImpactFeedbackGenerator(style = style).impactOccurred()
        }
    }
}
