package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.lumina.engine.protocol.DesktopCompanionSnapshot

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
 * band on an upright phone opens zoomed until it fills the height (up to 4x), so the session is
 * a readable column of the desktop instead of a strip between two empty bands.
 */
internal fun readableOpeningZoom(spareHeight: Float): Float =
    if (!spareHeight.isFinite() || spareHeight < 1.5f) 1f else minOf(MAX_OPENING_ZOOM, spareHeight)

private const val MAX_OPENING_ZOOM = 4f

/**
 * Where the focused window sits on the desktop, as fractions (0..1) of the shared screen, or null
 * when the host reports no geometry for it.
 */
internal fun focusedWindowFraction(snapshot: DesktopCompanionSnapshot?): Rect? {
    val viewport = snapshot?.workspaceViewport ?: return null
    if (viewport.width <= 0 || viewport.height <= 0) return null
    val window = snapshot.windows.firstOrNull { it.focused } ?: return null
    val x = window.x ?: return null
    val y = window.y ?: return null
    val w = window.width?.takeIf { it > 0 } ?: return null
    val h = window.height?.takeIf { it > 0 } ?: return null
    fun fx(value: Int) = ((value - viewport.x).toFloat() / viewport.width).coerceIn(0f, 1f)
    fun fy(value: Int) = ((value - viewport.y).toFloat() / viewport.height).coerceIn(0f, 1f)
    return Rect(fx(x), fy(y), fx(x + w), fy(y + h)).takeIf { it.width > 0f && it.height > 0f }
}

/** Fit the complete window into the area left above the keyboard. */
internal fun fitWindowTransform(area: Size, video: Size, focus: Rect): SunshineViewportTransform {
    val scale = minOf(area.width / video.width, area.height / video.height)
    val zoom = minOf(
        area.width / (scale * video.width * focus.width),
        area.height / (scale * video.height * focus.height),
    ).coerceIn(1f, MAX_OPENING_ZOOM)
    return SunshineViewportTransform(zoom, openingPan(area, video, zoom, focus))
}

/**
 * The pan that opens a zoomed session on [focus] (fractions of the picture): the whole window
 * when it fits, else its start (left and top edges), where text begins. Centred without a focus.
 */
internal fun openingPan(area: Size, video: Size, zoom: Float, focus: Rect?): Offset {
    if (area.width <= 0f || area.height <= 0f || video.width <= 0f || video.height <= 0f || zoom <= 1f) return Offset.Zero
    val scale = minOf(area.width / video.width, area.height / video.height)
    val imageWidth = video.width * scale * zoom
    val imageHeight = video.height * scale * zoom
    fun target(start: Float, end: Float, visible: Float) = when {
        focus == null -> .5f
        end - start <= visible -> (start + end) / 2f
        else -> start + visible / 2f
    }
    val u = target(focus?.left ?: 0f, focus?.right ?: 1f, (area.width / imageWidth).coerceAtMost(1f))
    val v = target(focus?.top ?: 0f, focus?.bottom ?: 1f, (area.height / imageHeight).coerceAtMost(1f))
    val pan = Offset(-(u - .5f) * imageWidth, -(v - .5f) * imageHeight)
    return ViewportMath.clampPan(area.width, area.height, video.width, video.height, zoom, pan)
}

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
