package com.luminaflex.ui.components.session

import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlinx.coroutines.coroutineScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import kotlin.math.sqrt
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Input vocabulary deliberately independent of the Sunshine transport module. */
sealed interface SunshineGestureEvent {
    data class MoveAbsolute(val x: Float, val y: Float) : SunshineGestureEvent
    data class MoveRelative(val dx: Float, val dy: Float) : SunshineGestureEvent
    data class Button(val button: Int, val pressed: Boolean) : SunshineGestureEvent
    data class Scroll(val dx: Float, val dy: Float) : SunshineGestureEvent
}

enum class SunshinePointerMode { Touch, Trackpad }

data class SunshineViewportTransform(val zoom: Float = 1f, val pan: Offset = Offset.Zero)

data class TrackpadInertiaConfig(
    val decayPerFrame: Float = 0.82f,
    val minVelocity: Float = 35f,
    val maxSpeed: Float = 3000f,
    val maxDurationMillis: Long = 300L,
)

/** Pure, bounded exponential decay used by the trackpad continuation. */
object TrackpadInertia {
    val Default = TrackpadInertiaConfig()

    fun velocityAt(initial: Offset, elapsedMillis: Long, config: TrackpadInertiaConfig = Default): Offset {
        if (!initial.x.isFinite() || !initial.y.isFinite()) return Offset.Zero
        val frames = (elapsedMillis.coerceAtLeast(0L) / 16f)
        val factor = config.decayPerFrame.coerceIn(0.01f, 0.999f).pow(frames)
        val speed = sqrt(initial.x * initial.x + initial.y * initial.y)
        val limited = if (speed > config.maxSpeed) config.maxSpeed / speed else 1f
        return initial * (factor * limited)
    }

    fun displacement(initial: Offset, elapsedMillis: Long, config: TrackpadInertiaConfig = Default): Offset {
        val frameCount = (elapsedMillis.coerceIn(0L, config.maxDurationMillis) / 16f)
        val decay = config.decayPerFrame.coerceIn(0.01f, 0.999f)
        val distance = (1f - decay.pow(frameCount)) / (1f - decay) * 16f / 1000f
        return velocityAt(initial, 0L, config) * distance
    }
}

private fun Float.pow(power: Float): Float = kotlin.math.exp(kotlin.math.ln(this) * power)

/** Fit-center and transformed viewport calculations shared by the gesture layer and UI. */
object SunshineViewportMath {
    fun imageRect(display: Size, video: Size): Size {
        if (!display.width.isFinite() || !display.height.isFinite() || !video.width.isFinite() || !video.height.isFinite() || display.width <= 0f || display.height <= 0f || video.width <= 0f || video.height <= 0f) return Size.Zero
        val scale = minOf(display.width / video.width, display.height / video.height)
        return Size(video.width * scale, video.height * scale)
    }

    /** Returns null when the point is in the letterbox or outside the stable hit region. */
    fun mapToNormalized(point: Offset, display: Size, video: Size, transform: SunshineViewportTransform): Offset? {
        if (!point.x.isFinite() || !point.y.isFinite() || point.x !in 0f..display.width || point.y !in 0f..display.height) return null
        val image = imageRect(display, video)
        if (image == Size.Zero) return null
        val zoom = transform.zoom.coerceIn(1f, 4f)
        val untransformed = (point - Offset(display.width / 2f, display.height / 2f) - transform.pan) / zoom +
            Offset(display.width / 2f, display.height / 2f)
        val left = (display.width - image.width) / 2f
        val top = (display.height - image.height) / 2f
        if (untransformed.x < left || untransformed.x > left + image.width || untransformed.y < top || untransformed.y > top + image.height) return null
        return Offset(((untransformed.x - left) / image.width).coerceIn(0f, 1f), ((untransformed.y - top) / image.height).coerceIn(0f, 1f))
    }

    fun clampPan(display: Size, video: Size, zoom: Float, pan: Offset): Offset {
        val image = imageRect(display, video)
        val z = zoom.coerceIn(1f, 4f)
        val limitX = ((image.width * z - display.width) / 2f).coerceAtLeast(0f)
        val limitY = ((image.height * z - display.height) / 2f).coerceAtLeast(0f)
        return Offset(pan.x.coerceIn(-limitX, limitX), pan.y.coerceIn(-limitY, limitY))
    }
}

/** Attach to an untransformed hit region; rendering alone receives the viewport transform. */
fun Modifier.sunshineGestures(
    mode: SunshinePointerMode,
    displaySize: Size,
    videoSize: Size,
    transform: SunshineViewportTransform,
    onTransform: (SunshineViewportTransform) -> Unit = {},
    onInput: (SunshineGestureEvent) -> Unit,
): Modifier = composed {
    val currentTransform by rememberUpdatedState(transform)
    val emit by rememberUpdatedState(onInput)
    val updateTransform by rememberUpdatedState(onTransform)
    pointerInput(mode, displaySize, videoSize) {
        coroutineScope {
            val animationScope = this
            var inertia: Job? = null
            awaitEachGesture {
                val first = awaitFirstDown()
                // Cancel on contact, not when beginning to wait for the next gesture.
                inertia?.cancel()
                inertia = null
                first.consume()
                val velocity = VelocityTracker()
                velocity.addPosition(first.uptimeMillis, first.position)
                var lastPosition = first.position
                var maxPointers = 1
                var moved = false
                var held = false
                var cancelled = false
                var multiStarted = false
                var multiMoved = false
                var multiAction = 0 // 0 undecided, 1 scroll, 2 viewport transform
                var multiStart = Offset.Zero
                var previousCentroid = Offset.Zero
                var startRadius = 0f
                var previousRadius = 0f
                var lastTime = first.uptimeMillis
                var localTransform = currentTransform
                val gain = (videoSize.width / displaySize.width.coerceAtLeast(1f)).coerceIn(0.6f, 2f) / localTransform.zoom
                fun absolute(point: Offset): Boolean {
                    val position = SunshineViewportMath.mapToNormalized(point, displaySize, videoSize, localTransform) ?: return false
                    emit(SunshineGestureEvent.MoveAbsolute(position.x, position.y))
                    return true
                }
                fun relative(delta: Offset) {
                    emit(SunshineGestureEvent.MoveRelative(delta.x * gain, delta.y * gain))
                }
                try {
                    while (true) {
                        val remainingHold = viewConfiguration.longPressTimeoutMillis - (lastTime - first.uptimeMillis)
                        val event = if (!moved && !held && !multiStarted && remainingHold > 0L) {
                            withTimeoutOrNull(remainingHold) { awaitPointerEvent() }
                        } else awaitPointerEvent()
                        if (event == null) {
                            if (mode == SunshinePointerMode.Trackpad || absolute(first.position)) {
                                emit(SunshineGestureEvent.Button(0, true))
                                held = true
                            }
                            // A hold beginning in a letterbox must not repeatedly time out.
                            if (!held) cancelled = true
                            if (cancelled) break
                            continue
                        }
                        if (event.changes.any { it.isConsumed }) { cancelled = true; break }
                        lastTime = event.changes.maxOf { it.uptimeMillis }
                        val active = event.changes.filter { it.pressed }
                        maxPointers = maxOf(maxPointers, active.size)
                        if (active.isEmpty()) {
                            event.changes.firstOrNull { it.id == first.id }?.let {
                                lastPosition = it.position
                                velocity.addPosition(it.uptimeMillis, it.position)
                            }
                            event.changes.forEach { it.consume() }
                            break
                        }
                        if (active.size >= 2) {
                            if (held) { emit(SunshineGestureEvent.Button(0, false)); held = false }
                            val centroid = active.map { it.position }.reduce { a, b -> a + b } / active.size.toFloat()
                            val radius = (active[0].position - active[1].position).getDistance() / 2f
                            if (!multiStarted) {
                                multiStarted = true
                                multiStart = centroid
                                previousCentroid = centroid
                                startRadius = radius
                                previousRadius = radius
                            }
                            val panDistance = (centroid - multiStart).getDistance()
                            val pinchDistance = abs(radius - startRadius)
                            if (multiAction == 0 && (panDistance > viewConfiguration.touchSlop || pinchDistance > viewConfiguration.touchSlop)) {
                                multiAction = if (mode == SunshinePointerMode.Touch || pinchDistance > viewConfiguration.touchSlop) 2 else 1
                                multiMoved = true
                            }
                            if (multiAction == 2) {
                                val scale = if (previousRadius > 0f) radius / previousRadius else 1f
                                val nextZoom = (localTransform.zoom * scale).coerceIn(1f, 4f)
                                val effectiveScale = nextZoom / localTransform.zoom
                                val center = Offset(displaySize.width / 2f, displaySize.height / 2f)
                                val nextPan = centroid - center - (previousCentroid - center - localTransform.pan) * effectiveScale
                                localTransform = SunshineViewportTransform(nextZoom, SunshineViewportMath.clampPan(displaySize, videoSize, nextZoom, nextPan))
                                updateTransform(localTransform)
                            } else if (multiAction == 1) {
                                val delta = centroid - previousCentroid
                                // Wheel ticks, not screen pixels. Native input retains sub-tick precision.
                                emit(SunshineGestureEvent.Scroll(delta.x / 48f, -delta.y / 48f))
                            }
                            previousCentroid = centroid
                            previousRadius = radius
                        } else if (!multiStarted) {
                            val change = active.first()
                            val delta = change.position - lastPosition
                            val total = change.position - first.position
                            velocity.addPosition(change.uptimeMillis, change.position)
                            if (!moved && total.getDistance() > viewConfiguration.touchSlop) {
                                moved = true
                                if (mode == SunshinePointerMode.Touch && !held && absolute(first.position)) {
                                    emit(SunshineGestureEvent.Button(0, true)); held = true
                                }
                                if (mode == SunshinePointerMode.Trackpad) relative(total)
                                else if (held) absolute(change.position)
                            } else if (moved || held) {
                                if (mode == SunshinePointerMode.Trackpad) relative(delta)
                                else if (held) absolute(change.position)
                            }
                            lastPosition = change.position
                        }
                        event.changes.forEach { it.consume() }
                    }
                    val inside = lastPosition.x in 0f..displaySize.width && lastPosition.y in 0f..displaySize.height
                    if (!cancelled && !moved && !multiMoved && !held && inside && maxPointers <= 3) {
                        if (mode == SunshinePointerMode.Trackpad || absolute(first.position)) {
                            val button = when (maxPointers) { 2 -> 1; 3 -> 2; else -> 0 }
                            emit(SunshineGestureEvent.Button(button, true))
                            emit(SunshineGestureEvent.Button(button, false))
                        }
                    } else if (!cancelled && moved && !held && !multiStarted && mode == SunshinePointerMode.Trackpad) {
                        val measured = velocity.calculateVelocity()
                        val initial = Offset(measured.x, measured.y) * gain
                        if (initial.getDistance() >= 220f) inertia = animationScope.launch {
                            var elapsed = 0L
                            while (elapsed < TrackpadInertia.Default.maxDurationMillis) {
                                delay(16L)
                                val next = TrackpadInertia.velocityAt(initial, elapsed)
                                if (next.getDistance() < TrackpadInertia.Default.minVelocity) break
                                emit(SunshineGestureEvent.MoveRelative(next.x * 0.016f, next.y * 0.016f))
                                elapsed += 16L
                            }
                        }
                    }
                } finally {
                    if (held) emit(SunshineGestureEvent.Button(0, false))
                }
            }
        }
    }
}
