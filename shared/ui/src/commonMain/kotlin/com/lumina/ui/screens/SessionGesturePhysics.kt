package com.lumina.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import com.lumina.ui.components.session.ViewportMath
import com.lumina.ui.platform.LuminaHapticFeedback
import com.lumina.ui.platform.LuminaHapticType
import com.lumina.ui.viewmodel.session.SessionViewportTransform
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.math.abs

/** Live pinch range — the scale may travel between here during the gesture. */
private const val MIN_ZOOM = 1f
private const val MAX_ZOOM = 4f

/**
 * Where a pinch settles when it ends: it stays where you left it, except that a near miss
 * of the whole picture (under 1.15x) settles back to fitting the screen.
 */
private val ZoomSnapPoints = floatArrayOf(1f)
private const val FIT_SNAP_BELOW = 1.15f
private const val SNAP_EPSILON = 0.01f

/** Fraction of the viewport, per side, the followed cursor may enter before the camera moves. */
private const val FOLLOW_MARGIN = 0.18f

private fun nearestSnap(value: Float): Float = if (value < FIT_SNAP_BELOW) ZoomSnapPoints.first() else value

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
 * The pan that keeps [point] (unscaled local coordinates) inside the viewport's inner area
 * at [zoom], moving only as much as needed — a camera that follows the cursor to the edges
 * and holds still while it moves around the middle.
 */
internal fun followPan(point: Offset, pan: Offset, zoom: Float, size: IntSize, frameWidth: Int = 0, frameHeight: Int = 0): Offset {
    val center = Offset(size.width / 2f, size.height / 2f)
    val screen = center + (point - center) * zoom + pan
    val marginX = size.width * FOLLOW_MARGIN
    val marginY = size.height * FOLLOW_MARGIN
    val dx = when {
        screen.x < marginX -> marginX - screen.x
        screen.x > size.width - marginX -> size.width - marginX - screen.x
        else -> 0f
    }
    val dy = when {
        screen.y < marginY -> marginY - screen.y
        screen.y > size.height - marginY -> size.height - marginY - screen.y
        else -> 0f
    }
    return clampPan(pan + Offset(dx, dy), zoom, size, frameWidth, frameHeight)
}

/**
 * Pinch-to-zoom viewport for touch clients, in the manner of Chrome Remote Desktop.
 *
 * - Only two or more fingers zoom and pan; one finger stays with the remote pointer.
 * - The scale follows the pinch around the fingers' centroid, so what you pinch stays
 *   under your fingers, and settles onto a snap point on release.
 * - The picture can never be dragged past its edges, including after the area or the
 *   remote resolution changes.
 * - While zoomed in, [follow] (the remote cursor, normalized to the frame) keeps the camera
 *   on the pointer: it moves only when the cursor nears an edge.
 *
 * [transform] is the single owner of zoom and pan (the session's viewport controller):
 * this modifier keeps no copy of its own, reading [transform] on every event and writing
 * through [onViewportTransform], which must update [transform] synchronously. A reset
 * elsewhere ("Fit") is therefore exactly where the next pinch starts.
 */
fun Modifier.luminaSpringViewportGestures(
    enabled: Boolean,
    transform: StateFlow<SessionViewportTransform>,
    haptics: LuminaHapticFeedback,
    onViewportTransform: (zoom: Float, panX: Float, panY: Float) -> Unit,
    follow: Offset? = null,
    frameWidth: Int = 0,
    frameHeight: Int = 0,
): Modifier = composed {
    val scope = rememberCoroutineScope()
    val currentHaptics by rememberUpdatedState(haptics)
    val write by rememberUpdatedState(onViewportTransform)
    // The pointer coroutine outlives recomposition: read the picture's current
    // resolution, never the one it started with.
    val frame by rememberUpdatedState(IntSize(frameWidth, frameHeight))
    var size by remember { mutableStateOf(IntSize.Zero) }
    var pinching by remember { mutableStateOf(false) }
    var settleJob by remember { mutableStateOf<Job?>(null) }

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

    // Follow the cursor while zoomed, unless the fingers are steering the view.
    LaunchedEffect(enabled, transform, follow, size, frameWidth, frameHeight) {
        if (!enabled || follow == null || size == IntSize.Zero) return@LaunchedEffect
        if (frameWidth <= 0 || frameHeight <= 0) return@LaunchedEffect
        combine(transform.map { it.zoom }.distinctUntilChanged(), snapshotFlow { pinching }) { zoom, held -> zoom to held }
            .collectLatest { (zoom, held) ->
                if (held || zoom <= MIN_ZOOM + SNAP_EPSILON) return@collectLatest
                val scale = minOf(size.width / frameWidth.toFloat(), size.height / frameHeight.toFloat())
                val drawWidth = frameWidth * scale
                val drawHeight = frameHeight * scale
                val point = Offset(
                    (size.width - drawWidth) / 2f + follow.x * drawWidth,
                    (size.height - drawHeight) / 2f + follow.y * drawHeight,
                )
                val target = followPan(point, pan(), zoom, size, frameWidth, frameHeight)
                if (target == pan()) return@collectLatest
                Animatable(pan(), Offset.VectorConverter).animateTo(
                    target,
                    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                ) { commit(zoom(), value) }
            }
    }

    if (!enabled) return@composed this

    onSizeChanged { size = it }.pointerInput(transform) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false)
            var transformed = false
            do {
                val event = awaitPointerEvent()
                val fingers = event.changes.count { it.pressed }
                if (fingers >= 2) {
                    if (!transformed) {
                        settleJob?.cancel()
                        transformed = true
                        pinching = true
                    }
                    // Like a photo viewer: the picture scales exactly with the fingers' spread,
                    // the spot between them stays under them, and moving them pans one to one.
                    val zoom = zoom()
                    val pan = pan()
                    val centroid = event.calculateCentroid(useCurrent = true)
                    val newZoom = (zoom * event.calculateZoom()).coerceIn(MIN_ZOOM, MAX_ZOOM)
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

            if (transformed) {
                pinching = false
                val fromZoom = zoom()
                val snapTarget = nearestSnap(fromZoom)
                val fromPan = pan()
                settleJob = scope.launch {
                    coroutineScope {
                        if (abs(snapTarget - fromZoom) > SNAP_EPSILON) {
                            currentHaptics.perform(LuminaHapticType.ZoomSnap)
                            launch {
                                Animatable(fromZoom).animateTo(
                                    snapTarget,
                                    spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow),
                                ) { commit(value, pan()) }
                            }
                        }
                        launch {
                            Animatable(fromPan, Offset.VectorConverter).animateTo(
                                clampPan(fromPan, snapTarget, size, frame.width, frame.height),
                                spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
                            ) { commit(zoom(), value) }
                        }
                    }
                }
            }
        }
    }
}
