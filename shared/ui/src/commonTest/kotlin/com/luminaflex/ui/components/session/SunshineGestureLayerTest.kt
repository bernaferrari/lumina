package com.luminaflex.ui.components.session

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SunshineGestureLayerTest {
    private val display = Size(1000f, 600f)
    private val video = Size(1920f, 1080f)

    @Test fun letterboxIsRejected() {
        assertNull(SunshineViewportMath.mapToNormalized(Offset(500f, 2f), display, video, SunshineViewportTransform()))
        assertEquals(
            Offset(.5f, .5f),
            SunshineViewportMath.mapToNormalized(Offset(500f, 300f), display, video, SunshineViewportTransform()),
        )
    }

    @Test fun zoomPanMappingIsInverseOfTransform() {
        val t = SunshineViewportTransform(2f, Offset(100f, -40f))
        val center = Offset(display.width / 2 + 100f, display.height / 2 - 40f)
        assertEquals(Offset(.5f, .5f), SunshineViewportMath.mapToNormalized(center, display, video, t))
        assertEquals(Offset(600f, 260f), center)
    }

    @Test fun panIsBoundToVisibleImage() {
        val bounded = SunshineViewportMath.clampPan(display, video, 2f, Offset(10000f, -10000f))
        assertEquals(500f, bounded.x, 0.001f)
        assertEquals(-262.5f, bounded.y, 0.001f)
        assertEquals(Offset.Zero, SunshineViewportMath.clampPan(display, video, 1f, Offset(10f, 10f)))
    }

    @Test fun pointerFollowIsStableAtFitAndInTheViewportCenter() {
        val fit = SunshineViewportMath.followPointer(display, video, SunshineViewportTransform(), Offset(4f, 300f))
        assertEquals(SunshineViewportTransform(), fit)
        val zoomed = SunshineViewportTransform(2f, Offset.Zero)
        assertEquals(zoomed, SunshineViewportMath.followPointer(display, video, zoomed, Offset(500f, 300f)))
    }

    @Test fun pointerFollowMovesTowardAnEdgeAndRespectsPanBounds() {
        val zoomed = SunshineViewportTransform(2f, Offset.Zero)
        val next = SunshineViewportMath.followPointer(display, video, zoomed, Offset(2f, 300f))
        assertTrue(next.pan.x > 0f)

        val bounded = SunshineViewportMath.followPointer(
            display,
            video,
            SunshineViewportTransform(2f, Offset(499f, 0f)),
            Offset(0f, 300f),
            maxStepFraction = 1f,
        )
        assertEquals(500f, bounded.pan.x, 0.001f)
    }

    @Test fun trackedVideoPointerPansWithoutNeedingTheFingerAtAnEdge() {
        val zoomed = SunshineViewportTransform(2f, Offset.Zero)
        val next = SunshineViewportMath.followVideoPointer(display, video, zoomed, Offset(video.width, video.height / 2f))
        assertTrue(next.pan.x < 0f)

        val bounded = SunshineViewportMath.followVideoPointer(
            display,
            video,
            SunshineViewportTransform(2f, Offset(-499f, 0f)),
            Offset(
                video.width,
                video.height / 2f,
            ),
            maxStepFraction = 1f,
        )
        assertEquals(-500f, bounded.pan.x, 0.001f)
    }

    @Test fun inertiaDecaysAndIsBounded() {
        val initial = Offset(2400f, 0f)
        val config = TrackpadInertiaConfig(maxDurationMillis = 300L)
        val start = TrackpadInertia.velocityAt(initial, 0L, config)
        val end = TrackpadInertia.velocityAt(initial, 300L, config)
        val travel = TrackpadInertia.displacement(initial, 300L, config)
        assertTrue(start.x <= config.maxSpeed)
        assertTrue(end.x < start.x)
        assertTrue(travel.x > 0f && travel.x < 3000f)
        assertEquals(travel, TrackpadInertia.displacement(initial, 9999L, config))
    }

    @Test fun inertiaThresholdCanBeConfigured() {
        val config = TrackpadInertiaConfig(minVelocity = 100f)
        assertTrue(TrackpadInertia.velocityAt(Offset(80f, 0f), 300L, config).x < config.minVelocity)
    }
}
