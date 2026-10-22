package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.delay
import kotlin.math.pow

/**
 * The one trackpad feel behind every surface that moves the remote pointer (the docked pad
 * and dragging over the picture), so they can't drift apart.
 *
 * - Pointer acceleration, as on macOS and Chrome Remote Desktop: a slow finger moves the
 *   pointer a little over a desktop pixel per dp, for hitting a close button; a hard, fast one
 *   up to eight, for flinging it across the screen. The curve steepens late, so ordinary
 *   movement keeps the feel it had and only a forceful flick reaches the top. Speed is smoothed so one jittery sample can't jump the gain.
 * - A flick glides briefly after the finger lifts; a slow lift stops dead.
 * - Two-finger scrolling carries on with momentum, like any phone list.
 */
internal class TrackpadMotion(
    /** Physical pixels per dp on this screen. */
    private val pixelsPerDp: Float,
) {
    private var lastUptimeMillis = -1L
    private var smoothedSpeed = 0f

    /** A finger landed: speed starts from rest. */
    fun reset(uptimeMillis: Long) {
        lastUptimeMillis = uptimeMillis
        smoothedSpeed = 0f
    }

    /** A finger [delta] in screen pixels at [uptimeMillis], as desktop pixels to move by. */
    fun pointer(delta: Offset, uptimeMillis: Long): Offset {
        val elapsed = if (lastUptimeMillis < 0L) FRAME_MILLIS else (uptimeMillis - lastUptimeMillis).coerceIn(MIN_SAMPLE_MILLIS, 100L)
        lastUptimeMillis = uptimeMillis
        val dp = delta / pixelsPerDp.coerceAtLeast(0.1f)
        val speed = dp.getDistance() / elapsed * 1000f
        smoothedSpeed = smoothedSpeed + (speed - smoothedSpeed) * SPEED_SMOOTHING
        return dp * pointerGain(smoothedSpeed)
    }

    companion object {
        const val FRAME_MILLIS = 16L

        /** Touch screens sample about every 8ms; two samples closer than that aren't a burst of speed. */
        private const val MIN_SAMPLE_MILLIS = 8L

        /** Desktop pixels per dp of finger travel at [dpPerSecond]. */
        fun pointerGain(dpPerSecond: Float): Float {
            val t = ((dpPerSecond - SLOW_SPEED) / (FAST_SPEED - SLOW_SPEED)).coerceIn(0f, 1f)
            val everyday = SLOW_GAIN + (FAST_GAIN - SLOW_GAIN) * t.pow(GAIN_CURVE)
            // Past an ordinary fast move, a forceful flick keeps gaining, up to FORCEFUL_GAIN.
            val force = ((dpPerSecond - FAST_SPEED) / (FORCEFUL_SPEED - FAST_SPEED)).coerceIn(0f, 1f)
            return everyday + (FORCEFUL_GAIN - FAST_GAIN) * force
        }

        /**
         * A flick's glide from [velocity] (screen px/s), as screen-pixel steps handed to [step]
         * with the uptime they stand for. Returns at once for a slow lift.
         */
        suspend fun glide(velocity: Offset, startUptimeMillis: Long, step: (delta: Offset, uptimeMillis: Long) -> Unit) =
            decay(velocity, startUptimeMillis, GLIDE_MIN_SPEED, GLIDE_DECAY, GLIDE_MAX_FRAMES, step)

        /** Scroll momentum from [velocity] (screen px/s), as screen-pixel steps handed to [step]. */
        suspend fun momentum(velocity: Offset, startUptimeMillis: Long, step: (delta: Offset, uptimeMillis: Long) -> Unit) =
            decay(velocity, startUptimeMillis, MOMENTUM_MIN_SPEED, MOMENTUM_DECAY, MOMENTUM_MAX_FRAMES, step)

        private suspend fun decay(
            velocity: Offset,
            startUptimeMillis: Long,
            minSpeed: Float,
            decayPerFrame: Float,
            maxFrames: Int,
            step: (Offset, Long) -> Unit,
        ) {
            if (!velocity.x.isFinite() || !velocity.y.isFinite() || velocity.getDistance() < minSpeed) return
            var perFrame = velocity * (FRAME_MILLIS / 1000f)
            var uptime = startUptimeMillis
            repeat(maxFrames) {
                delay(FRAME_MILLIS)
                perFrame *= decayPerFrame
                if (perFrame.getDistance() < 0.5f) return
                uptime += FRAME_MILLIS
                step(perFrame, uptime)
            }
        }

        private const val SLOW_SPEED = 40f
        private const val FAST_SPEED = 800f
        private const val SLOW_GAIN = 1.2f
        private const val FAST_GAIN = 5.5f
        private const val GAIN_CURVE = 1.4f
        private const val FORCEFUL_SPEED = 1400f
        private const val FORCEFUL_GAIN = 8f
        private const val SPEED_SMOOTHING = 0.5f

        // In screen px/s: a clear flick, losing a share per frame, over within a few frames.
        private const val GLIDE_MIN_SPEED = 500f
        private const val GLIDE_DECAY = 0.72f
        private const val GLIDE_MAX_FRAMES = 10

        // Scrolling coasts longer, like a phone list, and stops on the next touch.
        private const val MOMENTUM_MIN_SPEED = 300f
        private const val MOMENTUM_DECAY = 0.94f
        private const val MOMENTUM_MAX_FRAMES = 90
    }
}
