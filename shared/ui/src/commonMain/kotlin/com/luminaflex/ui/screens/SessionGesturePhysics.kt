package com.luminaflex.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.pointerInput
import com.luminaflex.ui.platform.LuminaHapticFeedback
import com.luminaflex.ui.platform.LuminaHapticType
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

/** Live pinch range — the scale may travel between here during the gesture. */
private const val MIN_ZOOM = 1f
private const val MAX_ZOOM = 4f

/** Snap points the scale settles onto when a pinch ends. */
private val ZoomSnapPoints = floatArrayOf(1f, 2f, 3f)

/** Skip the snap animation + haptic when already within this of a snap point. */
private const val SNAP_EPSILON = 0.02f

/** Scales the last pan delta (px/event) to an approximate release velocity (px/s). */
private const val MOMENTUM_VELOCITY_SCALE = 32f

/** Caps the fling velocity so a hard flick can't send the viewport flying. */
private const val MAX_MOMENTUM_VELOCITY = 6000f

private fun nearestSnap(value: Float): Float = ZoomSnapPoints.minByOrNull { abs(it - value) } ?: value

/**
 * Spring-damped pinch-zoom + momentum pan for the tablet remote-desktop viewport.
 *
 * Replaces the raw [detectTransformGestures] clamp:
 * - While pinching, the scale tracks live (clamped to [MIN_ZOOM]..[MAX_ZOOM]) and the
 *   pan follows the centroid when zoomed in.
 * - On release, the scale springs toward the nearest snap point in [ZoomSnapPoints]
 *   (1x, 2x, 3x) and the viewport drifts with momentum that decays exponentially.
 *   At 1x the pan settles back to the origin.
 * - A [LuminaHapticType.ZoomSnap] cue fires when the scale actually moves to a new
 *   snap point.
 *
 * State is seeded once from [initialZoom]/[initialPanX]/[initialPanY]; the modifier
 * is the sole writer of the viewport transform, so the seed is authoritative. Every
 * change (live, spring and momentum) is reported through [onViewportTransform], which
 * the host routes back into the viewport state it uses to render.
 *
 * @param enabled when false the modifier is inert and emits nothing.
 */
fun Modifier.luminaSpringViewportGestures(
    enabled: Boolean,
    initialZoom: Float,
    initialPanX: Float,
    initialPanY: Float,
    haptics: LuminaHapticFeedback,
    onViewportTransform: (zoom: Float, panX: Float, panY: Float) -> Unit,
): Modifier = composed {
    val scope = rememberCoroutineScope()
    var zoom by remember { mutableFloatStateOf(initialZoom) }
    var panX by remember { mutableFloatStateOf(initialPanX) }
    var panY by remember { mutableFloatStateOf(initialPanY) }

    LaunchedEffect(enabled, zoom, panX, panY) {
        if (enabled) onViewportTransform(zoom, panX, panY)
    }

    if (!enabled) return@composed this

    pointerInput(Unit) {
        var settleJob: Job? = null
        while (coroutineContext.isActive) {
            var lastPanX = 0f
            var lastPanY = 0f
            detectTransformGestures { _, pan, zoomDelta, _ ->
                // A new touch interrupts any in-flight settle so the user keeps
                // direct control the moment their fingers land again.
                settleJob?.cancel()
                settleJob = null
                lastPanX = pan.x
                lastPanY = pan.y
                val newZoom = (zoom * zoomDelta).coerceIn(MIN_ZOOM, MAX_ZOOM)
                val canPan = newZoom > MIN_ZOOM
                zoom = newZoom
                panX = if (canPan) panX + pan.x else 0f
                panY = if (canPan) panY + pan.y else 0f
            }

            // Gesture released — run the spring snap + momentum drift concurrently
            // (so the next gesture can cancel them mid-flight).
            val fromZoom = zoom
            val fromPanX = panX
            val fromPanY = panY
            val snapTarget = nearestSnap(fromZoom)
            val releaseVx =
                (lastPanX * MOMENTUM_VELOCITY_SCALE).coerceIn(-MAX_MOMENTUM_VELOCITY, MAX_MOMENTUM_VELOCITY)
            val releaseVy =
                (lastPanY * MOMENTUM_VELOCITY_SCALE).coerceIn(-MAX_MOMENTUM_VELOCITY, MAX_MOMENTUM_VELOCITY)

            settleJob =
                scope.launch {
                    coroutineScope {
                        if (abs(snapTarget - fromZoom) > SNAP_EPSILON) {
                            haptics.perform(LuminaHapticType.ZoomSnap)
                            launch {
                                val a = Animatable(fromZoom)
                                a.animateTo(
                                    targetValue = snapTarget,
                                    animationSpec =
                                    spring(
                                        dampingRatio = Spring.DampingRatioLowBouncy,
                                        stiffness = Spring.StiffnessMediumLow,
                                    ),
                                ) { zoom = value }
                            }
                        }
                        if (snapTarget > MIN_ZOOM) {
                            // Zoomed in: let the pan drift with exponential momentum.
                            launch {
                                val a = Animatable(fromPanX)
                                a.animateDecay(releaseVx, exponentialDecay()) { panX = value }
                            }
                            launch {
                                val a = Animatable(fromPanY)
                                a.animateDecay(releaseVy, exponentialDecay()) { panY = value }
                            }
                        } else {
                            // Snapped to 1x: bring the pan back to the origin.
                            launch {
                                val a = Animatable(fromPanX)
                                a.animateTo(
                                    targetValue = 0f,
                                    animationSpec =
                                    spring(
                                        dampingRatio = Spring.DampingRatioNoBouncy,
                                        stiffness = Spring.StiffnessMedium,
                                    ),
                                ) { panX = value }
                            }
                            launch {
                                val a = Animatable(fromPanY)
                                a.animateTo(
                                    targetValue = 0f,
                                    animationSpec =
                                    spring(
                                        dampingRatio = Spring.DampingRatioNoBouncy,
                                        stiffness = Spring.StiffnessMedium,
                                    ),
                                ) { panY = value }
                            }
                        }
                    }
                }
        }
    }
}
