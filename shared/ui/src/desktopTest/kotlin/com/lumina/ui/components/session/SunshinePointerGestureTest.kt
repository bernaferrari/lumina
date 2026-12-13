package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.unit.Density
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class SunshinePointerGestureTest {
    private fun withScene(mode: SunshinePointerMode, test: (ImageComposeScene, MutableList<SunshineGestureEvent>) -> Unit) {
        val events = mutableListOf<SunshineGestureEvent>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier.fillMaxSize().sunshineGestures(
                    mode,
                    Size(400f, 400f),
                    Size(800f, 400f),
                    SunshineViewportTransform(),
                    onInput = events::add,
                ),
            )
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            test(scene, events)
        } finally {
            scene.close()
        }
    }
    private fun ImageComposeScene.send(type: PointerEventType, point: Offset, time: Long) {
        sendPointerEvent(eventType = type, position = point, type = PointerType.Touch, timeMillis = time)
        render(time * 1_000_000)
    }

    @Test fun trackpadTapDoesNotTeleportPointer() = withScene(SunshinePointerMode.Trackpad) { scene, events ->
        scene.send(PointerEventType.Press, Offset(150f, 150f), 100)
        scene.send(PointerEventType.Release, Offset(150f, 150f), 150)
        assertEquals(listOf<SunshineGestureEvent>(SunshineGestureEvent.Button(0, true), SunshineGestureEvent.Button(0, false)), events)
    }

    @Test fun directTouchRejectsLetterboxAndMapsImageCentre() = withScene(SunshinePointerMode.Touch) { scene, events ->
        scene.send(PointerEventType.Press, Offset(200f, 20f), 100)
        scene.send(PointerEventType.Release, Offset(200f, 20f), 150)
        assertTrue(events.isEmpty())
        scene.send(PointerEventType.Press, Offset(200f, 200f), 300)
        scene.send(PointerEventType.Release, Offset(200f, 200f), 350)
        assertEquals(SunshineGestureEvent.MoveAbsolute(.5f, .5f), events.first())
        assertEquals(SunshineGestureEvent.Button(0, false), events.last())
    }

    @Test fun touchDragReleasesButtonWhenSurfaceDisappears() = withScene(SunshinePointerMode.Touch) { scene, events ->
        scene.send(PointerEventType.Press, Offset(200f, 200f), 100)
        scene.send(PointerEventType.Move, Offset(260f, 200f), 200)
        assertTrue(events.contains(SunshineGestureEvent.Button(0, true)))
        scene.setContent { Box(Modifier.fillMaxSize()) }
        Snapshot.sendApplyNotifications()
        scene.render(300_000_000)
        assertEquals(SunshineGestureEvent.Button(0, false), events.last())
    }

    @Test fun smallTrackpadMovesAccumulateWithoutClicking() = withScene(SunshinePointerMode.Trackpad) { scene, events ->
        scene.send(PointerEventType.Press, Offset(100f, 200f), 100)
        repeat(30) { scene.send(PointerEventType.Move, Offset(101f + it, 200f), 120L + it * 20) }
        scene.send(PointerEventType.Release, Offset(130f, 200f), 900)
        // A slow finger is precise: a little over a desktop pixel per dp (the test screen is 1 px/dp).
        val travel = events.filterIsInstance<SunshineGestureEvent.MoveRelative>().sumOf { it.dx.toDouble() }
        assertTrue(travel in 32.0..50.0, "Slow moves add up, about one for one: $travel")
        assertTrue(events.none { it is SunshineGestureEvent.Button })
    }

    @Test fun twoFingerScrollNeverEndsInRightClick() = checkScroll(SunshinePointerMode.Trackpad)

    @Test fun twoFingerSwipeScrollsAtFitInTouchMode() = checkScroll(SunshinePointerMode.Touch)

    private fun checkScroll(mode: SunshinePointerMode) = withScene(mode) { scene, events ->
        fun pointers(type: PointerEventType, y: Float, pressed: Boolean, time: Long, second: Boolean = true) {
            val points = mutableListOf(ComposeScenePointer(PointerId(1), Offset(140f, y), pressed, PointerType.Touch))
            if (second) points.add(ComposeScenePointer(PointerId(2), Offset(240f, y), pressed, PointerType.Touch))
            scene.sendPointerEvent(eventType = type, pointers = points, timeMillis = time)
            scene.render(time * 1_000_000)
        }
        pointers(PointerEventType.Press, 200f, true, 100, false)
        pointers(PointerEventType.Press, 200f, true, 120)
        pointers(PointerEventType.Move, 230f, true, 160)
        pointers(PointerEventType.Move, 254f, true, 200)
        pointers(PointerEventType.Release, 254f, false, 240)
        assertTrue(events.any { it is SunshineGestureEvent.Scroll })
        assertTrue(
            events.none {
                it is SunshineGestureEvent.Button ||
                    it is SunshineGestureEvent.MoveAbsolute ||
                    it is SunshineGestureEvent.MoveRelative
            },
        )
        assertTrue(events.filterIsInstance<SunshineGestureEvent.Scroll>().all { kotlin.math.abs(it.dy) < 1f })
    }

    @Test fun twoFingerTapRightClicksWithoutMovingPointer() = withScene(SunshinePointerMode.Trackpad) { scene, events ->
        fun points(pressed: Boolean, second: Boolean) = buildList {
            add(ComposeScenePointer(PointerId(1), Offset(100f, 200f), pressed, PointerType.Touch))
            if (second) add(ComposeScenePointer(PointerId(2), Offset(200f, 200f), pressed, PointerType.Touch))
        }
        scene.sendPointerEvent(eventType = PointerEventType.Press, pointers = points(true, false), timeMillis = 100)
        scene.sendPointerEvent(eventType = PointerEventType.Press, pointers = points(true, true), timeMillis = 120)
        scene.sendPointerEvent(eventType = PointerEventType.Release, pointers = points(false, true), timeMillis = 180)
        scene.render(200_000_000)
        assertEquals(listOf<SunshineGestureEvent>(SunshineGestureEvent.Button(1, true), SunshineGestureEvent.Button(1, false)), events)
    }

    @Test fun aFlickGlidesBrieflyAndANewTouchStopsIt() = withScene(SunshinePointerMode.Trackpad) { scene, events ->
        scene.send(PointerEventType.Press, Offset(100f, 200f), 100)
        scene.send(PointerEventType.Move, Offset(130f, 200f), 116)
        scene.send(PointerEventType.Move, Offset(180f, 200f), 132)
        scene.send(PointerEventType.Move, Offset(240f, 200f), 148)
        scene.send(PointerEventType.Release, Offset(250f, 200f), 164)
        val atLift = events.size
        Thread.sleep(60)
        scene.render(230_000_000)
        assertTrue(events.size > atLift, "A flick carries the pointer on a little")
        Thread.sleep(400)
        scene.render(700_000_000)
        val settled = events.size
        Thread.sleep(100)
        scene.render(800_000_000)
        assertEquals(settled, events.size, "The glide is brief and ends on its own")
        scene.send(PointerEventType.Press, Offset(250f, 200f), 820)
        scene.send(PointerEventType.Release, Offset(250f, 200f), 830)
    }

    @Test fun aSlowLiftStopsDead() = withScene(SunshinePointerMode.Trackpad) { scene, events ->
        scene.send(PointerEventType.Press, Offset(100f, 200f), 100)
        scene.send(PointerEventType.Move, Offset(110f, 200f), 200)
        scene.send(PointerEventType.Move, Offset(118f, 200f), 300)
        scene.send(PointerEventType.Move, Offset(124f, 200f), 400)
        scene.send(PointerEventType.Release, Offset(124f, 200f), 500)
        val atLift = events.size
        Thread.sleep(60)
        scene.render(600_000_000)
        assertEquals(atLift, events.size, "A slow lift must not glide")
    }

    @Test fun pinchInEitherModeZoomsWithoutSendingMouseInput() {
        SunshinePointerMode.entries.forEach { mode ->
            val events = mutableListOf<SunshineGestureEvent>()
            val transforms = mutableListOf<SunshineViewportTransform>()
            val scene = ImageComposeScene(400, 400, Density(1f)) {
                Box(
                    Modifier.fillMaxSize().sunshineGestures(
                        mode,
                        Size(400f, 400f),
                        Size(800f, 400f),
                        SunshineViewportTransform(),
                        onTransform = transforms::add,
                        onInput = events::add,
                    ),
                )
            }
            fun send(type: PointerEventType, radius: Float, pressed: Boolean, time: Long) {
                scene.sendPointerEvent(
                    eventType = type,
                    pointers = listOf(
                        ComposeScenePointer(PointerId(1), Offset(200f - radius, 200f), pressed, PointerType.Touch),
                        ComposeScenePointer(PointerId(2), Offset(200f + radius, 200f), pressed, PointerType.Touch),
                    ),
                    timeMillis = time,
                )
                scene.render(time * 1_000_000)
            }
            try {
                Snapshot.sendApplyNotifications()
                scene.render()
                scene.sendPointerEvent(
                    eventType = PointerEventType.Press,
                    pointers = listOf(
                        ComposeScenePointer(PointerId(1), Offset(150f, 200f), true, PointerType.Touch),
                    ),
                    timeMillis = 100,
                )
                scene.render(100_000_000)
                send(PointerEventType.Press, 50f, true, 120)
                send(PointerEventType.Move, 100f, true, 160)
                send(PointerEventType.Release, 100f, false, 200)
                assertEquals(2f, transforms.last().zoom, "Pinch must zoom in $mode")
                assertTrue(events.isEmpty(), "Pinching must not send desktop input in $mode: $events")
            } finally {
                scene.close()
            }
        }
    }
}
