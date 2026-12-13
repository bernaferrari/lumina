package com.lumina.ui.screens

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import com.lumina.ui.components.session.SCROLL_PIXELS_PER_TICK
import com.lumina.ui.components.session.ViewportMath
import com.lumina.ui.viewmodel.session.SessionViewportTransform
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/** Live pinch range — the scale may travel between here during the gesture. */
private const val MIN_ZOOM = 1f
private const val MAX_ZOOM = 4f

/** What two fingers on the picture are doing, decided once they move past the touch slop. */
private enum class TwoFingerMode { Undecided, Pinch, Pan, Scroll }

/** How many touch slops a two-finger pan must spread before it may zoom. */
private const val PAN_TO_PINCH_SLOPS = 3f

/**
 * Where a pan may go at [zoom]. The gestures cover the whole video area, letterbox included,
 * and the picture is fitted inside it: zoomed in, it may grow into the letterbox and pan
 * until its edges meet the area's edges, never further. Without a frame size, the picture
 * is taken to fill the area.
 */
internal fun clampPan(pan: Offset, zoom: Float, size: IntSize, frameWidth: Int = 0, frameHeight: Int = 0): Offset = ViewportMath.clampPan(
    displayWidth = size.width.toFloat(),
    displayHeight = size.height.toFloat(),
    videoWidth = if (frameWidth > 0) frameWidth.toFloat() else size.width.toFloat(),
    videoHeight = if (frameHeight > 0) frameHeight.toFloat() else size.height.toFloat(),
    zoom = zoom,
    pan = pan,
)

/**
 * The pan that puts [point] (unscaled local coordinates) in the middle of the viewport at
 * [zoom], as far as the picture's edges allow: a camera that keeps the cursor centred, as
 * Chrome Remote Desktop's trackpad does.
 */
internal fun followPan(point: Offset, zoom: Float, size: IntSize, frameWidth: Int = 0, frameHeight: Int = 0): Offset {
    val center = Offset(size.width / 2f, size.height / 2f)
    // s = center + (p - center) * zoom + pan, with s = center.
    return clampPan((center - point) * zoom, zoom, size, frameWidth, frameHeight)
}

/**
 * The camera pan that keeps [follow] (a pointer normalized to the frame) in the middle of the
 * [area] at [zoom], or null when there's nothing to follow. Shared by the drawing, which must
 * place the picture in the same frame as the pointer, and the camera's owner.
 */
internal fun followCameraPan(follow: Offset, zoom: Float, area: IntSize, frameWidth: Int, frameHeight: Int): Offset? {
    if (zoom <= MIN_ZOOM || area == IntSize.Zero || frameWidth <= 0 || frameHeight <= 0) return null
    val scale = minOf(area.width / frameWidth.toFloat(), area.height / frameHeight.toFloat())
    val drawWidth = frameWidth * scale
    val drawHeight = frameHeight * scale
    val point = Offset(
        (area.width - drawWidth) / 2f + follow.x * drawWidth,
        (area.height - drawHeight) / 2f + follow.y * drawHeight,
    )
    return followPan(point, zoom, area, frameWidth, frameHeight)
}

/**
 * Pinch-to-zoom viewport for touch clients, in the manner of Chrome Remote Desktop.
 *
 * - Only two or more fingers zoom and pan; one finger stays with the remote pointer.
 * - Nothing moves until the fingers clearly spread or travel; then the gesture is a pinch
 *   (zoom and pan) or a pan (zoom held). The scale follows the fingers' centroid, so what
 *   you pinch stays under your fingers, and lifting them leaves the picture where it is.
 * - The picture can never be dragged past its edges, including after the area or the
 *   remote resolution changes.
 * - While zoomed in, [follow] (the remote cursor, normalized to the frame) keeps the camera
 *   on the pointer: the cursor stays in the middle and the picture moves under it.
 *
 * [transform] is the single owner of zoom and pan (the session's viewport controller):
 * this modifier keeps no copy of its own, reading [transform] on every event and writing
 * through [onViewportTransform], which must update [transform] synchronously. A reset
 * elsewhere ("Fit") is therefore exactly where the next pinch starts.
 */
fun Modifier.luminaSpringViewportGestures(
    enabled: Boolean,
    transform: StateFlow<SessionViewportTransform>,
    onViewportTransform: (zoom: Float, panX: Float, panY: Float) -> Unit,
    follow: Offset? = null,
    frameWidth: Int = 0,
    frameHeight: Int = 0,
    /** True while two fingers steer the camera; the drawing stops following the pointer then. */
    pinchingState: MutableState<Boolean>? = null,
    onScroll: ((Float, Float) -> Unit)? = null,
): Modifier = composed {
    val scroll by rememberUpdatedState(onScroll)
    val write by rememberUpdatedState(onViewportTransform)
    // The pointer coroutine outlives recomposition: read the picture's current
    // resolution, never the one it started with.
    val frame by rememberUpdatedState(IntSize(frameWidth, frameHeight))
    var size by remember { mutableStateOf(IntSize.Zero) }
    val ownPinching = remember { mutableStateOf(false) }
    val pinchingHolder: MutableState<Boolean> = pinchingState ?: ownPinching
    var pinching by pinchingHolder

    fun zoom() = transform.value.zoom
    fun pan() = transform.value.let { Offset(it.panX, it.panY) }
    fun commit(zoom: Float, pan: Offset) = write(zoom, pan.x, pan.y)

    // A new area or remote resolution changes where the picture's edges are.
    LaunchedEffect(enabled, transform, size, frameWidth, frameHeight) {
        if (!enabled || size == IntSize.Zero) return@LaunchedEffect
        val current = pan()
        val clamped = clampPan(current, zoom(), size, frameWidth, frameHeight)
        if (clamped != current) commit(zoom(), clamped)
    }

    // Keep the cursor centred while zoomed, unless the fingers are steering the view. The
    // picture is drawn there in the same frame as the pointer (see [followCameraPan]); this
    // records it with the camera's owner, so the next pinch starts from what is on screen.
    LaunchedEffect(enabled, transform, follow, size, frameWidth, frameHeight, pinching) {
        if (!enabled || follow == null || pinching) return@LaunchedEffect
        val zoom = zoom()
        val target = followCameraPan(follow, zoom, size, frameWidth, frameHeight) ?: return@LaunchedEffect
        if (target != pan()) commit(zoom, target)
    }

    if (!enabled) return@composed this

    onSizeChanged { size = it }.pointerInput(transform) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var transformed = false
            // Two fingers resting on glass jitter by a few pixels. Like Photos, Maps and Chrome
            // Remote Desktop, nothing moves until they clearly spread or travel, and then the
            // gesture is a pinch (zoom and pan) or a pan (zoom held) until a finger lifts.
            val slop = viewConfiguration.touchSlop
            var mode = TwoFingerMode.Undecided
            var startSpan = 0f
            var startCentroid = Offset.Zero
            do {
                val event = awaitPointerEvent()
                val fingers = event.changes.count { it.pressed }
                if (fingers != 2) {
                    // A lifted finger ends the decision; the next pair decides afresh.
                    mode = TwoFingerMode.Undecided
                    startSpan = 0f
                } else {
                    val span = event.calculateCentroidSize(useCurrent = true) * 2f
                    val centroidNow = event.calculateCentroid(useCurrent = true)
                    if (mode == TwoFingerMode.Undecided) {
                        // The event that puts the second finger down doesn't count it yet.
                        if (startSpan == 0f) {
                            // Measured from where the fingers were before this event, which is
                            // the first to count both of them.
                            startSpan = event.calculateCentroidSize(useCurrent = false) * 2f
                            startCentroid = event.calculateCentroid(useCurrent = false)
                            if (startSpan == 0f) continue
                        }
                        mode = when {
                            abs(span - startSpan) > slop -> TwoFingerMode.Pinch
                            (centroidNow - startCentroid).getDistance() > slop -> {
                                if (zoom() <= MIN_ZOOM && scroll != null) TwoFingerMode.Scroll else TwoFingerMode.Pan
                            }
                            else -> TwoFingerMode.Undecided
                        }
                        if (mode == TwoFingerMode.Undecided) {
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                            continue
                        }
                    } else if (mode == TwoFingerMode.Pan && abs(span - startSpan) > slop * PAN_TO_PINCH_SLOPS) {
                        // A pan that turns into a deliberate pinch may zoom after all.
                        mode = TwoFingerMode.Pinch
                    }
                    if (mode == TwoFingerMode.Scroll) {
                        // At fit there is no camera travel. Keep sub-tick precision for slow swipes.
                        val delta = event.calculatePan() / SCROLL_PIXELS_PER_TICK
                        if (delta != Offset.Zero) scroll?.invoke(delta.x, -delta.y)
                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                        continue
                    }
                    if (!transformed) {
                        transformed = true
                        pinching = true
                    }
                    // Like a photo viewer: the picture scales exactly with the fingers' spread,
                    // the spot between them stays under them, and moving them pans one to one.
                    val zoom = zoom()
                    val pan = pan()
                    val centroid = centroidNow
                    val zoomChange = if (mode == TwoFingerMode.Pinch) event.calculateZoom() else 1f
                    val newZoom = (zoom * zoomChange).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    val center = Offset(size.width / 2f, size.height / 2f)
                    // The layer scales about its centre and then moves by `pan`, so a screen point
                    // s shows content point p where s = center + (p - center) * zoom + pan.
                    // Holding p under the centroid while zoom changes gives this pan:
                    val fromCenter = centroid - center
                    val anchored = fromCenter - (fromCenter - pan) * (newZoom / zoom)
                    commit(newZoom, clampPan(anchored + event.calculatePan(), newZoom, size, frame.width, frame.height))
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                }
            } while (event.changes.any { it.pressed })

            // Lifting the fingers leaves the picture exactly where they put it, as the system
            // pinch does: no snap, no glide.
            if (transformed) pinching = false
        }
    }
}
