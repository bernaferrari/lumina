package com.lumina.ui.components.session

import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TrackpadMotionTest {
    @Test fun aSlowFingerIsPreciseAndAFastOneCrossesTheScreen() {
        assertEquals(1.2f, TrackpadMotion.pointerGain(10f), 0.001f)
        assertEquals(5.5f, TrackpadMotion.pointerGain(800f), 0.001f, "An ordinary fast move")
        assertEquals(8f, TrackpadMotion.pointerGain(5_000f), 0.001f, "A forceful flick goes further still")
        val gains = listOf(40f, 150f, 300f, 600f, 800f, 1100f, 1400f).map(TrackpadMotion::pointerGain)
        assertEquals(gains.sorted(), gains, "Faster never moves the pointer less")
    }

    @Test fun theSameTravelGoesFurtherWhenFlickedThanWhenDragged() {
        fun travel(stepMillis: Long): Float {
            val motion = TrackpadMotion(pixelsPerDp = 1f)
            motion.reset(0L)
            var total = 0f
            repeat(20) { total += motion.pointer(Offset(10f, 0f), (it + 1) * stepMillis).x }
            return total
        }
        val dragged = travel(stepMillis = 200L) // 50 dp/s
        val flicked = travel(stepMillis = 8L) // 1250 dp/s
        assertEquals(200f * 1.2f, dragged, 25f, "A slow drag moves a little over a desktop pixel per dp")
        assertTrue(flicked > dragged * 3f, "A flick carries the same 200 dp much further: $flicked vs $dragged")
    }

    @Test fun oneJitterySampleCannotJumpTheGain() {
        val motion = TrackpadMotion(pixelsPerDp = 1f)
        motion.reset(0L)
        repeat(10) { motion.pointer(Offset(2f, 0f), (it + 1) * 40L) } // 50 dp/s
        // A single sample arriving 1ms after the last reads as a burst of speed.
        val burst = motion.pointer(Offset(2f, 0f), 401L).x
        assertTrue(burst < 2f * 3f, "Smoothing keeps a lone spike from a full-speed jump: $burst")
    }

    @Test fun aSlowLiftDoesNotGlideAndAFlickGlidesBriefly() = runTest {
        var steps = 0
        TrackpadMotion.glide(Offset(200f, 0f), 0L) { _, _ -> steps++ }
        assertEquals(0, steps, "Below a clear flick, the pointer stops dead")

        var travel = 0f
        TrackpadMotion.glide(Offset(2_000f, 0f), 0L) { step, _ ->
            steps++
            travel += step.x
        }
        assertTrue(steps in 1..10, "A glide is a few frames: $steps")
        assertTrue(travel < 2_000f * 0.1f, "and carries well under a tenth of a second's travel: $travel")
    }

    @Test fun scrollingCoastsLongerThanThePointerGlides() = runTest {
        var glide = 0
        var momentum = 0
        TrackpadMotion.glide(Offset(1_500f, 0f), 0L) { _, _ -> glide++ }
        TrackpadMotion.momentum(Offset(1_500f, 0f), 0L) { _, _ -> momentum++ }
        assertTrue(momentum > glide * 3, "A flicked list keeps going: $momentum frames vs $glide")
    }
}
