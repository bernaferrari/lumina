package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Offset

/**
 * The one arithmetic core behind the pinching viewports. Both surfaces that clamp pan route
 * through [clampPan] and differ only in the inputs they feed it:
 *
 * - The Sunshine layer aspect-fits the video inside the display, so pan may travel until the
 *   zoomed *image rect* reaches the display edges ([SunshineViewportMath.clampPan]).
 * - The session spring viewport scales its frame to cover the whole surface, so it passes the
 *   display itself as the video — the "image" is the viewport
 *   ([com.lumina.ui.screens.SessionGesturePhysics] keeps its own follow/snap camera on top).
 *
 * Deliberate unification of the two formerly drifted implementations:
 * - The result folds -0.0 into 0.0 (the session's old convention) so a centred picture
 *   compares equal to [Offset.Zero]; Sunshine previously could return -0.0 components.
 * - Degenerate sizes return [Offset.Zero] instead of dividing by zero; the session's old
 *   formula could throw for a zoom below 1 (unreachable — both callers bound zoom to 1..4).
 * - The zoom itself is *not* coerced here: Sunshine bounds it to 1..4 before calling and the
 *   session bounds it while pinching, so each adapter keeps its own zoom policy.
 */
/**
 * The zoom a session opens at, given how many times taller the area is than the width-fitted
 * picture ([spareHeight]). A picture that already fills most of the area stays fitted; a thin
 * band on an upright phone opens at 2x, or less when 2x would overfill the height.
 */
internal fun readableOpeningZoom(spareHeight: Float): Float =
    if (!spareHeight.isFinite() || spareHeight < 1.5f) 1f else minOf(2f, spareHeight)

object ViewportMath {
    /** The closest pan to [pan] that keeps the zoomed, aspect-fit video covering the display. */
    fun clampPan(displayWidth: Float, displayHeight: Float, videoWidth: Float, videoHeight: Float, zoom: Float, pan: Offset): Offset {
        if (!displayWidth.isFinite() ||
            !displayHeight.isFinite() ||
            !videoWidth.isFinite() ||
            !videoHeight.isFinite() ||
            displayWidth <= 0f ||
            displayHeight <= 0f ||
            videoWidth <= 0f ||
            videoHeight <= 0f
        ) {
            return Offset.Zero
        }
        val scale = minOf(displayWidth / videoWidth, displayHeight / videoHeight)
        val imageWidth = videoWidth * scale
        val imageHeight = videoHeight * scale
        val limitX = ((imageWidth * zoom - displayWidth) / 2f).coerceAtLeast(0f)
        val limitY = ((imageHeight * zoom - displayHeight) / 2f).coerceAtLeast(0f)
        // "+ 0f" folds -0.0 into 0.0 so a centred picture compares equal to Offset.Zero.
        return Offset(pan.x.coerceIn(-limitX, limitX) + 0f, pan.y.coerceIn(-limitY, limitY) + 0f)
    }
}
