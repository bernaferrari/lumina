package com.lumina.ui.components.session

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import androidx.compose.ui.unit.dp
import kotlin.math.sqrt

/** Input vocabulary deliberately independent of the Sunshine transport module. */
sealed interface SunshineGestureEvent {
    data class MoveAbsolute(val x: Float, val y: Float) : SunshineGestureEvent
    data class MoveRelative(val dx: Float, val dy: Float) : SunshineGestureEvent
    data class Button(val button: Int, val pressed: Boolean) : SunshineGestureEvent
    data class Scroll(val dx: Float, val dy: Float) : SunshineGestureEvent

    /** A three-finger horizontal swipe: -1 for the previous workspace, 1 for the next. Never sent to the remote. */
    data class WorkspaceSwipe(val direction: Int) : SunshineGestureEvent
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
        if (!display.width.isFinite() ||
            !display.height.isFinite() ||
            !video.width.isFinite() ||
            !video.height.isFinite() ||
            display.width <= 0f ||
            display.height <= 0f ||
            video.width <= 0f ||
            video.height <= 0f
        ) {
            return Size.Zero
        }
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
        if (untransformed.x < left ||
            untransformed.x > left + image.width ||
            untransformed.y < top ||
            untransformed.y > top + image.height
        ) {
            return null
        }
        return Offset(((untransformed.x - left) / image.width).coerceIn(0f, 1f), ((untransformed.y - top) / image.height).coerceIn(0f, 1f))
    }

    fun clampPan(display: Size, video: Size, zoom: Float, pan: Offset): Offset {
        val image = imageRect(display, video)
        val z = zoom.coerceIn(1f, 4f)
        val limitX = ((image.width * z - display.width) / 2f).coerceAtLeast(0f)
        val limitY = ((image.height * z - display.height) / 2f).coerceAtLeast(0f)
        return Offset(pan.x.coerceIn(-limitX, limitX), pan.y.coerceIn(-limitY, limitY))
    }

    /** Projects a point in video pixels through the current fit-center transform. */
    fun videoPointToDisplay(display: Size, video: Size, transform: SunshineViewportTransform, point: Offset): Offset? {
        val image = imageRect(display, video)
        if (image == Size.Zero ||
            !point.x.isFinite() ||
            !point.y.isFinite() ||
            point.x !in 0f..video.width ||
            point.y !in 0f..video.height
        ) {
            return null
        }
        val left = (display.width - image.width) / 2f
        val top = (display.height - image.height) / 2f
        val imagePoint = Offset(left + point.x / video.width * image.width, top + point.y / video.height * image.height)
        val center = Offset(display.width / 2f, display.height / 2f)
        return center + (imagePoint - center) * transform.zoom.coerceIn(1f, 4f) + transform.pan
    }

    /** Keeps a locally tracked remote pointer inside the zoomed viewport dead zone. */
    fun followVideoPointer(
        display: Size,
        video: Size,
        transform: SunshineViewportTransform,
        point: Offset,
        edgeFraction: Float = 0.18f,
        maxStepFraction: Float = 0.018f,
    ): SunshineViewportTransform {
        if (transform.zoom <= 1f) return transform.copy(zoom = transform.zoom.coerceIn(1f, 4f))
        val displayPoint = videoPointToDisplay(display, video, transform, point) ?: return transform
        val edge = edgeFraction.coerceIn(0.08f, 0.35f)
        val step = maxStepFraction.coerceIn(0.004f, 0.05f)
        fun edgeMotion(position: Float, extent: Float): Float {
            val band = extent * edge
            val amount = when {
                position < band -> (band - position) / band
                position > extent - band -> (position - (extent - band)) / band
                else -> 0f
            }
            val direction = when {
                position < band -> 1f
                position > extent - band -> -1f
                else -> 0f
            }
            return direction * amount * amount * extent * step
        }
        return transform.copy(
            pan = clampPan(
                display,
                video,
                transform.zoom,
                transform.pan + Offset(
                    edgeMotion(displayPoint.x, display.width),
                    edgeMotion(displayPoint.y, display.height),
                ),
            ),
        )
    }

    /** Advances the camera while direct input is held near an edge of a zoomed viewport. */
    fun followPointer(
        display: Size,
        video: Size,
        transform: SunshineViewportTransform,
        pointer: Offset,
        edgeFraction: Float = 0.18f,
        maxStepFraction: Float = 0.018f,
    ): SunshineViewportTransform {
        val zoom = transform.zoom.coerceIn(1f, 4f)
        if (zoom <= 1f ||
            imageRect(display, video) == Size.Zero ||
            !pointer.x.isFinite() ||
            !pointer.y.isFinite() ||
            pointer.x !in 0f..display.width ||
            pointer.y !in 0f..display.height ||
            mapToNormalized(pointer, display, video, transform) == null
        ) {
            return transform.copy(zoom = zoom)
        }

        val edge = edgeFraction.coerceIn(0.08f, 0.35f)
        fun edgeMotion(position: Float, extent: Float): Float {
            val band = extent * edge
            val amount = when {
                position < band -> (band - position) / band
                position > extent - band -> (position - (extent - band)) / band
                else -> 0f
            }
            val direction = when {
                position < band -> 1f
                position > extent - band -> -1f
                else -> 0f
            }
            return direction * amount * amount * extent * maxStepFraction.coerceIn(0.004f, 0.05f)
        }

        val nextPan = transform.pan + Offset(
            edgeMotion(pointer.x, display.width),
            edgeMotion(pointer.y, display.height),
        )
        return transform.copy(zoom = zoom, pan = clampPan(display, video, zoom, nextPan))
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
    sunshineMouseInput(displaySize, videoSize, transform, onInput).pointerInput(mode, displaySize, videoSize) {
        coroutineScope {
            val animationScope = this
            var inertia: Job? = null
            var trackedVideoPointer: Offset? = null
            awaitEachGesture {
                if (currentTransform.zoom <= 1f) trackedVideoPointer = null
                val first = awaitFirstDown()
                // Cancel on contact, not when beginning to wait for the next gesture.
                inertia?.cancel()
                inertia = null
                if (first.type == PointerType.Mouse) return@awaitEachGesture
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
                var threeFinger = false
                var swipe = Offset.Zero
                var lastTime = first.uptimeMillis
                var localTransform = currentTransform
                val gain = (videoSize.width / displaySize.width.coerceAtLeast(1f)).coerceIn(0.6f, 2f) / localTransform.zoom
                fun followCamera(point: Offset) {
                    val followed = SunshineViewportMath.followPointer(displaySize, videoSize, localTransform, point)
                    if (followed != localTransform) {
                        localTransform = followed
                        updateTransform(localTransform)
                    }
                }
                fun absolute(point: Offset, followPointer: Boolean = false): Boolean {
                    if (followPointer) followCamera(point)
                    val position = SunshineViewportMath.mapToNormalized(point, displaySize, videoSize, localTransform) ?: return false
                    emit(SunshineGestureEvent.MoveAbsolute(position.x, position.y))
                    return true
                }
                fun relative(delta: Offset) {
                    emit(SunshineGestureEvent.MoveRelative(delta.x * gain, delta.y * gain))
                }
                fun trackpadDelta(delta: Offset) {
                    if (localTransform.zoom <= 1f) {
                        trackedVideoPointer = null
                        relative(delta)
                        return
                    }
                    val current = trackedVideoPointer ?: SunshineViewportMath.mapToNormalized(
                        Offset(displaySize.width / 2f, displaySize.height / 2f),
                        displaySize,
                        videoSize,
                        localTransform,
                    )?.let { Offset(it.x * videoSize.width, it.y * videoSize.height) }
                        ?: Offset(videoSize.width / 2f, videoSize.height / 2f)
                    val next = Offset(
                        (current.x + delta.x * gain).coerceIn(0f, videoSize.width),
                        (current.y + delta.y * gain).coerceIn(0f, videoSize.height),
                    )
                    trackedVideoPointer = next
                    val followed = SunshineViewportMath.followVideoPointer(displaySize, videoSize, localTransform, next)
                    if (followed != localTransform) {
                        localTransform = followed
                        updateTransform(localTransform)
                    }
                    emit(SunshineGestureEvent.MoveAbsolute(next.x / videoSize.width, next.y / videoSize.height))
                }
                try {
                    while (true) {
                        val remainingHold = viewConfiguration.longPressTimeoutMillis - (lastTime - first.uptimeMillis)
                        val event = if (!moved && !held && !multiStarted && remainingHold > 0L) {
                            withTimeoutOrNull(remainingHold) { awaitPointerEvent() }
                        } else {
                            awaitPointerEvent()
                        }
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
                        if (event.changes.any { it.isConsumed }) {
                            cancelled = true
                            break
                        }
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
                            if (held) {
                                emit(SunshineGestureEvent.Button(0, false))
                                held = false
                            }
                            val centroid = active.map { it.position }.reduce { a, b -> a + b } / active.size.toFloat()
                            // Three fingers belong to the desktop, not the remote pointer: they only
                            // measure a horizontal swipe to change workspace.
                            if (active.size >= 3 && !threeFinger) {
                                threeFinger = true
                                previousCentroid = centroid
                            }
                            if (threeFinger) {
                                swipe += centroid - previousCentroid
                                previousCentroid = centroid
                                if (swipe.getDistance() > viewConfiguration.touchSlop) multiMoved = true
                                event.changes.forEach { it.consume() }
                                continue
                            }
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
                            if (multiAction == 0 &&
                                (panDistance > viewConfiguration.touchSlop || pinchDistance > viewConfiguration.touchSlop)
                            ) {
                                multiAction = if (mode == SunshinePointerMode.Touch || pinchDistance > viewConfiguration.touchSlop) 2 else 1
                                multiMoved = true
                            }
                            if (multiAction == 2) {
                                val scale = if (previousRadius > 0f) radius / previousRadius else 1f
                                val nextZoom = (localTransform.zoom * scale).coerceIn(1f, 4f)
                                val effectiveScale = nextZoom / localTransform.zoom
                                val center = Offset(displaySize.width / 2f, displaySize.height / 2f)
                                val nextPan = centroid - center - (previousCentroid - center - localTransform.pan) * effectiveScale
                                localTransform =
                                    SunshineViewportTransform(
                                        nextZoom,
                                        SunshineViewportMath.clampPan(displaySize, videoSize, nextZoom, nextPan),
                                    )
                                trackedVideoPointer = null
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
                                    emit(SunshineGestureEvent.Button(0, true))
                                    held = true
                                }
                                if (mode == SunshinePointerMode.Trackpad) {
                                    trackpadDelta(total)
                                } else if (held) {
                                    absolute(change.position, followPointer = true)
                                }
                            } else if (moved || held) {
                                if (mode == SunshinePointerMode.Trackpad) {
                                    trackpadDelta(delta)
                                } else if (held) {
                                    absolute(change.position, followPointer = true)
                                }
                            }
                            lastPosition = change.position
                        }
                        event.changes.forEach { it.consume() }
                    }
                    if (threeFinger && !cancelled && abs(swipe.x) >= 64.dp.toPx() && abs(swipe.x) > abs(swipe.y) * 1.5f) {
                        emit(SunshineGestureEvent.WorkspaceSwipe(if (swipe.x < 0f) 1 else -1))
                    }
                    val inside = lastPosition.x in 0f..displaySize.width && lastPosition.y in 0f..displaySize.height
                    if (!cancelled && !moved && !multiMoved && !held && inside && maxPointers <= 3) {
                        if (mode == SunshinePointerMode.Trackpad || absolute(first.position)) {
                            val button = when (maxPointers) {
                                2 -> 1
                                3 -> 2
                                else -> 0
                            }
                            emit(SunshineGestureEvent.Button(button, true))
                            emit(SunshineGestureEvent.Button(button, false))
                        }
                    } else if (!cancelled && moved && !held && !multiStarted && mode == SunshinePointerMode.Trackpad) {
                        val measured = velocity.calculateVelocity()
                        val initial = Offset(measured.x, measured.y)
                        if (initial.getDistance() >= 220f) {
                            inertia = animationScope.launch {
                                var elapsed = 0L
                                while (elapsed < TrackpadInertia.Default.maxDurationMillis) {
                                    delay(16L)
                                    val next = TrackpadInertia.velocityAt(initial, elapsed)
                                    if (next.getDistance() < TrackpadInertia.Default.minVelocity) break
                                    trackpadDelta(next * 0.016f)
                                    elapsed += 16L
                                }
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
