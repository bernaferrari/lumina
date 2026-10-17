package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.scene.ComposeScenePointer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.platform.NoOpLuminaHaptics
import com.lumina.ui.screens.luminaSpringViewportGestures
import com.lumina.ui.viewmodel.session.SessionViewportTransform
import kotlinx.coroutines.flow.MutableStateFlow
import java.awt.Canvas
import java.awt.event.MouseEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
class SessionVideoCanvasGestureTest {
    private sealed interface Event {
        data class AbsoluteTap(val x: Float, val y: Float) : Event
        data class AbsoluteDragStart(val x: Float, val y: Float) : Event
        data class AbsoluteMove(val x: Float, val y: Float) : Event
        data object AbsoluteDragEnd : Event
        data object TrackpadTap : Event
        data class TrackpadMove(val dx: Float, val dy: Float) : Event
        data class Scroll(val dx: Int, val dy: Int) : Event
        data class RightClick(val x: Float, val y: Float) : Event
        data class Button(val button: Int, val pressed: Boolean) : Event
        data class Collaborator(val x: Float, val y: Float, val active: Boolean) : Event
    }

    private fun withScene(
        mode: RemotePointerMode,
        remoteInputEnabled: Boolean = true,
        collaborationPointerEnabled: Boolean = false,
        supportsTabletGestures: Boolean = false,
        test: (ImageComposeScene, MutableList<Event>) -> Unit,
    ) {
        val events = mutableListOf<Event>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .sessionVideoCanvasGestures(
                        frameWidth = 800,
                        frameHeight = 400,
                        remoteInputEnabled = remoteInputEnabled,
                        collaborationPointerEnabled = collaborationPointerEnabled,
                        pointerMode = mode,
                        haptics = NoOpLuminaHaptics,
                        supportsTabletGestures = supportsTabletGestures,
                        onPointerMove = { x, y, active -> events += Event.Collaborator(x, y, active) },
                        onAbsoluteTap = { x, y -> events += Event.AbsoluteTap(x, y) },
                        onAbsoluteMove = { x, y -> events += Event.AbsoluteMove(x, y) },
                        onAbsoluteButtonDown = { x, y, button ->
                            events +=
                                if (button == 0) Event.AbsoluteDragStart(x, y) else Event.Button(button, true)
                        },
                        onAbsoluteButtonUp = { button ->
                            events += if (button ==
                                0
                            ) {
                                Event.AbsoluteDragEnd
                            } else {
                                Event.Button(button, false)
                            }
                        },
                        onTrackpadTap = { events += Event.TrackpadTap },
                        onTrackpadDrag = { dx, dy, _, _ -> events += Event.TrackpadMove(dx, dy) },
                        onRightClick = { x, y -> events += Event.RightClick(x, y) },
                        onMouseScroll = { dx, dy -> events += Event.Scroll(dx, dy) },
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
        sendPointerEvent(
            eventType = type,
            position = point,
            type = PointerType.Touch,
            timeMillis = time,
        )
        render(time * 1_000_000)
    }

    private fun ImageComposeScene.mouse(
        type: PointerEventType,
        point: Offset,
        time: Long,
        pressed: Boolean = false,
        secondary: Boolean = false,
    ) {
        sendPointerEvent(
            eventType = type,
            position = point,
            type = PointerType.Mouse,
            buttons = PointerButtons(isPrimaryPressed = pressed, isSecondaryPressed = secondary),
            timeMillis = time,
            nativeEvent = if (type == PointerEventType.Move) {
                MouseEvent(
                    Canvas(),
                    if (pressed ||
                        secondary
                    ) {
                        MouseEvent.MOUSE_DRAGGED
                    } else {
                        MouseEvent.MOUSE_MOVED
                    },
                    time,
                    0,
                    point.x.toInt(),
                    point.y.toInt(),
                    0,
                    false,
                )
            } else {
                null
            },
        )
        render(time * 1_000_000)
    }

    @Test
    fun touchUsesCurrentCanvasDimensionsAfterResizeWithoutRecreatingContent() {
        withScene(RemotePointerMode.ABSOLUTE) { scene, events ->
            scene.send(PointerEventType.Press, Offset(100f, 200f), 10)
            scene.send(PointerEventType.Release, Offset(100f, 200f), 20)
            scene.constraints = androidx.compose.ui.unit.Constraints.fixed(800, 400)
            scene.render(30_000_000)
            events.clear()
            scene.send(PointerEventType.Press, Offset(600f, 200f), 40)
            scene.send(PointerEventType.Release, Offset(600f, 200f), 50)
            val tap = events.filterIsInstance<Event.AbsoluteTap>().single()
            assertEquals(0.75f, tap.x, 0.001f)
            assertEquals(0.5f, tap.y, 0.001f)
        }
    }

    @Test
    fun physicalMouseButtonsReachVideoBeforeTheAncestorConsumesMain() {
        val events = mutableListOf<Event>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier.fillMaxSize().pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Main).changes.forEach { it.consume() }
                    }
                },
            ) {
                Box(
                    Modifier.fillMaxSize().sessionVideoCanvasGestures(
                        frameWidth = 800,
                        frameHeight = 400,
                        remoteInputEnabled = true,
                        collaborationPointerEnabled = false,
                        pointerMode = RemotePointerMode.TRACKPAD,
                        onAbsoluteButtonDown = { x, y, button ->
                            events +=
                                if (button == 0) Event.AbsoluteDragStart(x, y) else Event.Button(button, true)
                        },
                        onAbsoluteMove = { x, y -> events += Event.AbsoluteMove(x, y) },
                        onAbsoluteButtonUp = { button ->
                            events += if (button ==
                                0
                            ) {
                                Event.AbsoluteDragEnd
                            } else {
                                Event.Button(button, false)
                            }
                        },
                    ),
                )
            }
        }
        try {
            scene.render()
            scene.mouse(PointerEventType.Press, Offset(100f, 150f), 100, pressed = true)
            scene.mouse(PointerEventType.Release, Offset(200f, 225f), 120)
            assertEquals(
                listOf<Event>(Event.AbsoluteDragStart(.25f, .25f), Event.AbsoluteMove(.5f, .625f), Event.AbsoluteDragEnd),
                events,
            )
        } finally {
            scene.close()
        }
    }

    @Test
    fun physicalMousePressIsImmediateAndCoalescedReleaseKeepsTheDestination() {
        RemotePointerMode.entries.forEach { mode ->
            withScene(mode) { scene, events ->
                scene.mouse(PointerEventType.Press, Offset(100f, 150f), 100, pressed = true)
                assertEquals(listOf<Event>(Event.AbsoluteDragStart(.25f, .25f)), events)
                // Desktop event pumps can coalesce a fast drag into down/up.
                scene.mouse(PointerEventType.Release, Offset(200f, 225f), 120)
                assertEquals(
                    listOf<Event>(Event.AbsoluteDragStart(.25f, .25f), Event.AbsoluteMove(.5f, .625f), Event.AbsoluteDragEnd),
                    events,
                )
            }
        }
    }

    @Test
    fun desktopButtonStateKeepsCoalescedDragHeldUntilItsFinalMove() {
        withScene(RemotePointerMode.TRACKPAD) { scene, events ->
            scene.mouse(PointerEventType.Press, Offset(100f, 150f), 100, pressed = true)
            // Native desktop pumps may label an intermediate change Release
            // while the primary button is still down. Button state is authoritative.
            scene.sendPointerEvent(
                eventType = PointerEventType.Release,
                pointers = listOf(ComposeScenePointer(PointerId(0), Offset(100f, 150f), false, PointerType.Mouse)),
                buttons = PointerButtons(isPrimaryPressed = true),
                timeMillis = 110,
            )
            scene.render(110_000_000)
            assertEquals(listOf<Event>(Event.AbsoluteDragStart(.25f, .25f)), events)
            scene.mouse(PointerEventType.Move, Offset(200f, 225f), 120)
            assertEquals(
                listOf<Event>(Event.AbsoluteDragStart(.25f, .25f), Event.AbsoluteMove(.5f, .625f), Event.AbsoluteDragEnd),
                events,
            )
        }
    }

    @Test
    fun physicalMouseClicksTheHoveredPositionInBothTouchPreferences() {
        RemotePointerMode.entries.forEach { mode ->
            withScene(mode) { scene, events ->
                scene.mouse(PointerEventType.Move, Offset(100f, 150f), 50)
                events.clear()
                scene.mouse(PointerEventType.Press, Offset(100f, 150f), 100, pressed = true)
                scene.mouse(PointerEventType.Release, Offset(100f, 150f), 150)
                assertEquals(listOf<Event>(Event.AbsoluteDragStart(.25f, .25f), Event.AbsoluteDragEnd), events)
            }
        }
    }

    @Test
    fun physicalMouseDragsAtItsAbsolutePositionInBothTouchPreferences() {
        RemotePointerMode.entries.forEach { mode ->
            withScene(mode) { scene, events ->
                scene.mouse(PointerEventType.Press, Offset(100f, 150f), 100, pressed = true)
                scene.mouse(PointerEventType.Move, Offset(150f, 200f), 120, pressed = true)
                scene.mouse(PointerEventType.Move, Offset(200f, 225f), 140, pressed = true)
                scene.mouse(PointerEventType.Release, Offset(200f, 225f), 160)
                assertEquals(
                    listOf<Event>(
                        Event.AbsoluteDragStart(.25f, .25f),
                        Event.AbsoluteMove(.375f, .5f),
                        Event.AbsoluteMove(.5f, .625f),
                        Event.AbsoluteDragEnd,
                    ),
                    events,
                )
            }
        }
    }

    @Test
    fun physicalMouseHoldDoesNotBecomeATouchLongPress() = withScene(RemotePointerMode.TRACKPAD) { scene, events ->
        scene.mouse(PointerEventType.Press, Offset(100f, 150f), 100, pressed = true)
        scene.mouse(PointerEventType.Release, Offset(100f, 150f), 900)
        assertEquals(listOf<Event>(Event.AbsoluteDragStart(.25f, .25f), Event.AbsoluteDragEnd), events)
    }

    @Test
    fun physicalSecondaryButtonOpensTheContextMenuWithoutALeftClick() = withScene(RemotePointerMode.ABSOLUTE) { scene, events ->
        scene.mouse(PointerEventType.Press, Offset(100f, 150f), 100, secondary = true)
        scene.mouse(PointerEventType.Release, Offset(100f, 150f), 150)
        assertEquals(listOf<Event>(Event.Button(1, true), Event.Button(1, false)), events)
    }

    @Test
    fun removingTheMouseSurfaceReleasesItsHeldButtonAndCollaborator() = withScene(
        mode = RemotePointerMode.TRACKPAD,
        collaborationPointerEnabled = true,
    ) { scene, events ->
        scene.mouse(PointerEventType.Press, Offset(100f, 150f), 100, pressed = true)
        scene.mouse(PointerEventType.Move, Offset(200f, 225f), 120, pressed = true)
        scene.setContent { Box(Modifier.fillMaxSize()) }
        Snapshot.sendApplyNotifications()
        scene.render(200_000_000)
        assertEquals(1, events.count { it == Event.AbsoluteDragEnd })
        assertEquals(Event.Collaborator(0f, 0f, false), events.last())
    }

    @Test
    fun absoluteTapAndDragShareOneGestureArbiter() = withScene(RemotePointerMode.ABSOLUTE) { scene, events ->
        scene.send(PointerEventType.Press, Offset(100f, 200f), 100)
        scene.send(PointerEventType.Release, Offset(100f, 200f), 150)
        assertEquals(listOf<Event>(Event.AbsoluteTap(0.25f, 0.5f)), events)

        events.clear()
        scene.send(PointerEventType.Press, Offset(100f, 200f), 300)
        scene.send(PointerEventType.Move, Offset(130f, 200f), 320)
        scene.send(PointerEventType.Move, Offset(150f, 220f), 340)
        scene.send(PointerEventType.Release, Offset(150f, 220f), 360)

        assertTrue(events.first() is Event.AbsoluteDragStart)
        assertTrue(events.any { it is Event.AbsoluteMove })
        assertEquals(Event.AbsoluteDragEnd, events.last())
        assertFalse(events.any { it is Event.AbsoluteTap })
    }

    @Test
    fun trackpadTapLongPressAndMovementAreArbitrated() = withScene(RemotePointerMode.TRACKPAD) { scene, events ->
        scene.send(PointerEventType.Press, Offset(200f, 200f), 100)
        scene.send(PointerEventType.Release, Offset(200f, 200f), 150)
        assertEquals(listOf<Event>(Event.TrackpadTap), events)

        events.clear()
        scene.send(PointerEventType.Press, Offset(200f, 200f), 300)
        scene.send(PointerEventType.Release, Offset(200f, 200f), 900)
        assertEquals(listOf<Event>(Event.RightClick(0.5f, 0.5f)), events)

        events.clear()
        scene.send(PointerEventType.Press, Offset(100f, 200f), 1000)
        scene.send(PointerEventType.Move, Offset(130f, 200f), 1020)
        scene.send(PointerEventType.Move, Offset(160f, 220f), 1040)
        scene.send(PointerEventType.Release, Offset(160f, 220f), 1060)
        assertTrue(events.any { it is Event.TrackpadMove })
        assertFalse(events.any { it is Event.TrackpadTap || it is Event.RightClick })
    }

    @Test
    fun tabletTrackpadMovementUsesScrollTicks() = withScene(
        mode = RemotePointerMode.TRACKPAD,
        supportsTabletGestures = true,
    ) { scene, events ->
        scene.send(PointerEventType.Press, Offset(200f, 200f), 100)
        scene.send(PointerEventType.Move, Offset(230f, 180f), 120)
        scene.send(PointerEventType.Move, Offset(250f, 160f), 140)
        scene.send(PointerEventType.Release, Offset(250f, 160f), 160)
        val scrolls = events.filterIsInstance<Event.Scroll>()
        assertEquals(5, scrolls.sumOf { it.dx })
        assertEquals(5, scrolls.sumOf { it.dy })
        assertFalse(events.any { it is Event.TrackpadMove || it is Event.TrackpadTap })
    }

    @Test
    fun absoluteDragReleasedOutsideCanvasStillReleasesRemoteButton() = withScene(RemotePointerMode.ABSOLUTE) { scene, events ->
        scene.send(PointerEventType.Press, Offset(100f, 200f), 100)
        scene.send(PointerEventType.Move, Offset(130f, 200f), 120)
        scene.send(PointerEventType.Move, Offset(450f, 450f), 140)
        scene.send(PointerEventType.Release, Offset(450f, 450f), 160)

        assertEquals(1, events.count { it == Event.AbsoluteDragEnd })
        assertFalse(events.any { it is Event.AbsoluteTap })
    }

    @Test
    fun modalCancellationReleasesAbsoluteDragAndCollaborationPointer() = withScene(
        mode = RemotePointerMode.ABSOLUTE,
        collaborationPointerEnabled = true,
    ) { scene, events ->
        scene.send(PointerEventType.Press, Offset(100f, 200f), 100)
        scene.send(PointerEventType.Move, Offset(130f, 200f), 120)
        assertTrue(events.any { it is Event.AbsoluteDragStart })
        assertTrue(events.any { it == Event.Collaborator(0.325f, 0.5f, true) })

        scene.setContent { Box(Modifier.fillMaxSize()) }
        Snapshot.sendApplyNotifications()
        scene.render(300_000_000)

        assertEquals(1, events.count { it == Event.AbsoluteDragEnd })
        assertFalse(events.any { it is Event.AbsoluteTap })
        assertEquals(Event.Collaborator(0f, 0f, false), events.last())
    }

    @Test
    fun pointerModeChangeCancelsActiveDragBeforeInstallingTheNewMode() {
        val events = mutableListOf<Event>()
        var mode = RemotePointerMode.ABSOLUTE
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .sessionVideoCanvasGestures(
                        frameWidth = 800,
                        frameHeight = 400,
                        remoteInputEnabled = true,
                        collaborationPointerEnabled = false,
                        pointerMode = mode,
                        haptics = NoOpLuminaHaptics,
                        onAbsoluteMove = { x, y -> events += Event.AbsoluteMove(x, y) },
                        onAbsoluteButtonDown = { x, y, button ->
                            events +=
                                if (button == 0) Event.AbsoluteDragStart(x, y) else Event.Button(button, true)
                        },
                        onAbsoluteButtonUp = { button ->
                            events += if (button ==
                                0
                            ) {
                                Event.AbsoluteDragEnd
                            } else {
                                Event.Button(button, false)
                            }
                        },
                        onTrackpadDrag = { dx, dy, _, _ -> events += Event.TrackpadMove(dx, dy) },
                    ),
            )
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            scene.send(PointerEventType.Press, Offset(100f, 200f), 100)
            scene.send(PointerEventType.Move, Offset(130f, 200f), 120)

            mode = RemotePointerMode.TRACKPAD
            scene.setContent {
                Box(
                    Modifier
                        .fillMaxSize()
                        .sessionVideoCanvasGestures(
                            frameWidth = 800,
                            frameHeight = 400,
                            remoteInputEnabled = true,
                            collaborationPointerEnabled = false,
                            pointerMode = mode,
                            haptics = NoOpLuminaHaptics,
                            onAbsoluteMove = { x, y -> events += Event.AbsoluteMove(x, y) },
                            onAbsoluteButtonDown = { x, y, button ->
                                events +=
                                    if (button == 0) Event.AbsoluteDragStart(x, y) else Event.Button(button, true)
                            },
                            onAbsoluteButtonUp = { button ->
                                events +=
                                    if (button == 0) Event.AbsoluteDragEnd else Event.Button(button, false)
                            },
                            onTrackpadDrag = { dx, dy, _, _ -> events += Event.TrackpadMove(dx, dy) },
                        ),
                )
            }
            Snapshot.sendApplyNotifications()
            scene.render(300_000_000)

            assertEquals(1, events.count { it == Event.AbsoluteDragEnd })
            assertFalse(events.any { it is Event.AbsoluteTap })
        } finally {
            scene.close()
        }
    }

    @Test
    fun nativeOneFingerDragWinsBeforeViewportTransformHandler() {
        val events = mutableListOf<Event>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .sessionVideoCanvasGestures(
                        frameWidth = 800,
                        frameHeight = 400,
                        remoteInputEnabled = true,
                        collaborationPointerEnabled = false,
                        pointerMode = RemotePointerMode.ABSOLUTE,
                        haptics = NoOpLuminaHaptics,
                        supportsTabletGestures = true,
                        onAbsoluteButtonDown = { x, y, button ->
                            events +=
                                if (button == 0) Event.AbsoluteDragStart(x, y) else Event.Button(button, true)
                        },
                        onAbsoluteMove = { x, y -> events += Event.AbsoluteMove(x, y) },
                        onAbsoluteButtonUp = { button ->
                            events += if (button ==
                                0
                            ) {
                                Event.AbsoluteDragEnd
                            } else {
                                Event.Button(button, false)
                            }
                        },
                    ).luminaSpringViewportGestures(
                        enabled = true,
                        transform = MutableStateFlow(SessionViewportTransform()),
                        haptics = NoOpLuminaHaptics,
                        onViewportTransform = { _, _, _ -> },
                    ),
            )
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            scene.send(PointerEventType.Press, Offset(100f, 200f), 100)
            scene.send(PointerEventType.Move, Offset(140f, 200f), 120)
            scene.send(PointerEventType.Move, Offset(180f, 220f), 140)
            scene.send(PointerEventType.Release, Offset(180f, 220f), 160)

            assertTrue(events.first() is Event.AbsoluteDragStart)
            assertTrue(events.any { it is Event.AbsoluteMove })
            assertEquals(Event.AbsoluteDragEnd, events.last())
        } finally {
            scene.close()
        }
    }

    @Test
    fun secondPointerHandsViewportGestureBackWithoutNativeClickOrDrag() {
        val events = mutableListOf<Event>()
        val transforms = mutableListOf<Triple<Float, Float, Float>>()
        val owner = MutableStateFlow(SessionViewportTransform())
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .sessionVideoCanvasGestures(
                        frameWidth = 800,
                        frameHeight = 400,
                        remoteInputEnabled = true,
                        collaborationPointerEnabled = false,
                        pointerMode = RemotePointerMode.TRACKPAD,
                        haptics = NoOpLuminaHaptics,
                        supportsTabletGestures = true,
                        onTrackpadTap = { events += Event.TrackpadTap },
                        onTrackpadDrag = { dx, dy, _, _ -> events += Event.TrackpadMove(dx, dy) },
                    ).luminaSpringViewportGestures(
                        enabled = true,
                        transform = owner,
                        haptics = NoOpLuminaHaptics,
                        onViewportTransform = { zoom, panX, panY ->
                            owner.value = SessionViewportTransform(zoom, panX, panY)
                            transforms += Triple(zoom, panX, panY)
                        },
                    ),
            )
        }
        fun ImageComposeScene.sendPointers(type: PointerEventType, left: Offset, right: Offset, time: Long, pressed: Boolean) {
            sendPointerEvent(
                eventType = type,
                pointers = listOf(
                    ComposeScenePointer(PointerId(1), left, pressed, PointerType.Touch),
                    ComposeScenePointer(PointerId(2), right, pressed, PointerType.Touch),
                ),
                timeMillis = time,
            )
            render(time * 1_000_000)
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            transforms.clear()
            scene.sendPointerEvent(
                eventType = PointerEventType.Press,
                pointers = listOf(ComposeScenePointer(PointerId(1), Offset(100f, 200f), true, PointerType.Touch)),
                timeMillis = 100,
            )
            scene.render(100_000_000)
            scene.sendPointers(PointerEventType.Press, Offset(100f, 200f), Offset(300f, 200f), 120, true)
            scene.sendPointers(PointerEventType.Move, Offset(70f, 200f), Offset(330f, 200f), 160, true)
            scene.sendPointers(PointerEventType.Release, Offset(70f, 200f), Offset(330f, 200f), 200, false)

            assertTrue(transforms.any { it.first > 1f }, "The viewport should receive the two-finger transform")
            assertTrue(events.none { it is Event.TrackpadTap || it is Event.TrackpadMove })
        } finally {
            scene.close()
        }
    }

    @Test
    fun rotationKeepsTheRunningGestureLoopOnTheCurrentCanvasSize() {
        // Android keeps the composition through rotation (configChanges) and an iPad or a
        // desktop window simply resizes: no gesture key changes, so the running pointer loop
        // must map long-presses and scale trackpad motion with the size it has now.
        for (mode in listOf(RemotePointerMode.ABSOLUTE, RemotePointerMode.TRACKPAD)) {
            val canvas = androidx.compose.runtime.mutableStateOf(androidx.compose.ui.unit.IntSize(400, 400))
            val rightClicks = mutableListOf<Event.RightClick>()
            val dragAreas = mutableListOf<Pair<Float, Float>>()
            val scene = ImageComposeScene(800, 800, Density(1f)) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier
                            .size(canvas.value.width.dp, canvas.value.height.dp)
                            .sessionVideoCanvasGestures(
                                frameWidth = 800,
                                frameHeight = 400,
                                remoteInputEnabled = true,
                                collaborationPointerEnabled = false,
                                pointerMode = mode,
                                haptics = NoOpLuminaHaptics,
                                supportsTabletGestures = false,
                                onRightClick = { x, y -> rightClicks += Event.RightClick(x, y) },
                                onTrackpadDrag = { _, _, w, h -> dragAreas += w to h },
                            ),
                    )
                }
            }
            try {
                scene.render()
                canvas.value = androidx.compose.ui.unit.IntSize(800, 400)
                Snapshot.sendApplyNotifications()
                scene.render(10_000_000)

                scene.send(PointerEventType.Press, Offset(600f, 300f), 100)
                scene.send(PointerEventType.Release, Offset(600f, 300f), 900)
                val click = rightClicks.single()
                assertEquals(0.75f, click.x, 0.001f, "$mode long-press must map across the rotated width")
                assertEquals(0.75f, click.y, 0.001f, "$mode long-press must map across the rotated height")

                if (mode == RemotePointerMode.TRACKPAD) {
                    scene.send(PointerEventType.Press, Offset(100f, 100f), 1000)
                    scene.send(PointerEventType.Move, Offset(160f, 100f), 1020)
                    scene.send(PointerEventType.Move, Offset(220f, 100f), 1040)
                    scene.send(PointerEventType.Release, Offset(220f, 100f), 1060)
                    assertEquals(800f to 400f, dragAreas.last(), "Trackpad sensitivity must use the rotated area")
                }
            } finally {
                scene.close()
            }
        }
    }
}
