package com.lumina.android

import androidx.compose.ui.unit.IntSize

internal data class PictureInPictureAspect(val width: Int, val height: Int)

internal fun pictureInPictureEligible(connected: Boolean, appLockRequired: Boolean, pictureSize: IntSize?): Boolean =
    connected && !appLockRequired && pictureSize != null && pictureSize.width > 0 && pictureSize.height > 0

/**
 * Android accepts aspect ratios from 100:239 through 239:100. The long cross
 * multiplications avoid floating-point rounding at the exact platform bounds.
 */
internal fun clampedPictureInPictureAspect(width: Int, height: Int): PictureInPictureAspect {
    require(width > 0 && height > 0) { "Picture-in-picture needs positive picture dimensions" }
    return when {
        width.toLong() * 100L > height.toLong() * 239L -> PictureInPictureAspect(239, 100)
        height.toLong() * 100L > width.toLong() * 239L -> PictureInPictureAspect(100, 239)
        else -> PictureInPictureAspect(width, height)
    }
}

/** Failed or denied admission must restore the platform truth instead of leaving the UI stuck. */
internal fun pictureInPictureActiveAfterAdmission(entered: Boolean, platformActive: Boolean): Boolean = entered || platformActive
