package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import java.awt.Canvas
import java.awt.event.MouseEvent
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class SunshineMouseInputTest {
    private fun withScene(
        mode: SunshinePointerMode = SunshinePointerMode.Trackpad,
        transform: SunshineViewportTransform = SunshineViewportTransform(),
        windowFocused: Boolean = true,
        test: (ImageComposeScene, MutableList<SunshineGestureEvent>) -> Unit,
    ) {
        val events = mutableListOf<SunshineGestureEvent>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused = windowFocused
                },
            ) {
                Box(Modifier.fillMaxSize().sunshineGestures(mode, Size(400f, 400f), Size(800f, 400f), transform, onInput = events::add))
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            test(scene, events)
        } finally {
            scene.close()
        }
    }

    private fun ImageComposeScene.mouse(
        type: PointerEventType,
        point: Offset = Offset(200f, 200f),
        buttons: PointerButtons = PointerButtons(),
        scroll: Offset = Offset.Zero,
    ) {
        sendPointerEvent(
            eventType = type,
            position = point,
            type = PointerType.Mouse,
            buttons = buttons,
            scrollDelta = scroll,
            nativeEvent = if (type == PointerEventType.Move) {
                MouseEvent(Canvas(), MouseEvent.MOUSE_MOVED, 0L, 0, point.x.toInt(), point.y.toInt(), 0, false)
            } else {
                null
            },
        )
        render()
    }

    @Test
    fun explicitClickWorksBeforeWindowFocusArrivesButBackgroundHoverDoesNot() = withScene(windowFocused = false) { scene, events ->
        scene.mouse(PointerEventType.Move)
        assertTrue(events.isEmpty())
        scene.mouse(PointerEventType.Press, buttons = PointerButtons(isPrimaryPressed = true))
        scene.mouse(PointerEventType.Release)
        assertEquals(
            listOf(SunshineGestureEvent.Button(0, true), SunshineGestureEvent.Button(0, false)),
            events.filterIsInstance<SunshineGestureEvent.Button>(),
        )
    }

    @Test
    fun physicalMouseUsesAbsoluteHoverAndClickInBothTouchModes() {
        SunshinePointerMode.entries.forEach { mode ->
            withScene(mode) { scene, events ->
                scene.mouse(PointerEventType.Move, Offset(100f, 150f))
                assertEquals(SunshineGestureEvent.MoveAbsolute(.25f, .25f), events.last())
                scene.mouse(PointerEventType.Press, Offset(300f, 250f), PointerButtons(isPrimaryPressed = true))
                assertEquals(SunshineGestureEvent.MoveAbsolute(.75f, .75f), events[events.lastIndex - 1])
                assertEquals(SunshineGestureEvent.Button(0, true), events.last())
                scene.mouse(PointerEventType.Release, Offset(300f, 250f))
                assertEquals(
                    listOf(SunshineGestureEvent.Button(0, true), SunshineGestureEvent.Button(0, false)),
                    events.filterIsInstance<SunshineGestureEvent.Button>(),
                )
                assertTrue(events.none { it is SunshineGestureEvent.MoveRelative })
            }
        }
    }

    @Test
    fun mouseHonorsZoomPanAndRejectsLetterboxPresses() {
        withScene(transform = SunshineViewportTransform(2f, Offset(20f, 0f))) { scene, events ->
            scene.mouse(PointerEventType.Move, Offset(220f, 200f))
            assertEquals(SunshineGestureEvent.MoveAbsolute(.5f, .5f), events.last())
        }
        withScene { scene, events ->
            scene.mouse(PointerEventType.Press, Offset(200f, 20f), PointerButtons(isPrimaryPressed = true))
            scene.mouse(PointerEventType.Release, Offset(200f, 20f))
            assertTrue(events.isEmpty(), "Letterbox clicks must not target the previous remote cursor location")
        }
    }

    @Test
    fun rightMiddleDragAndWheelKeepTheirPhysicalMeaning() = withScene { scene, events ->
        scene.mouse(PointerEventType.Press, buttons = PointerButtons(isSecondaryPressed = true))
        scene.mouse(PointerEventType.Release)
        scene.mouse(PointerEventType.Press, buttons = PointerButtons(isTertiaryPressed = true))
        scene.mouse(PointerEventType.Move, Offset(280f, 220f), PointerButtons(isTertiaryPressed = true))
        scene.mouse(PointerEventType.Release, Offset(280f, 220f))
        assertEquals(
            listOf(
                SunshineGestureEvent.Button(1, true),
                SunshineGestureEvent.Button(1, false),
                SunshineGestureEvent.Button(2, true),
                SunshineGestureEvent.Button(2, false),
            ),
            events.filterIsInstance<SunshineGestureEvent.Button>(),
        )
        scene.mouse(PointerEventType.Scroll, scroll = Offset(.5f, 1.25f))
        assertEquals(SunshineGestureEvent.Scroll(.5f, -1.25f), events.last())
    }

    @Test
    fun disappearingSurfaceReleasesAnActiveMouseDrag() = withScene { scene, events ->
        scene.mouse(PointerEventType.Press, buttons = PointerButtons(isPrimaryPressed = true))
        scene.mouse(PointerEventType.Move, Offset(260f, 220f), PointerButtons(isPrimaryPressed = true))
        scene.setContent { Box(Modifier.fillMaxSize()) }
        Snapshot.sendApplyNotifications()
        scene.render()
        assertEquals(SunshineGestureEvent.Button(0, false), events.last())
    }

    @Test
    fun syntheticEnterAndStationaryMoveDoNotMoveRemotePointer() = withScene { scene, events ->
        scene.sendPointerEvent(
            eventType = PointerEventType.Enter,
            position = Offset(100f, 150f),
            type = PointerType.Mouse,
            buttons = PointerButtons(),
        )
        scene.render()
        assertTrue(events.isEmpty(), "Synthetic Enter without physical motion must not steer the host")
        scene.mouse(PointerEventType.Move, Offset(100f, 150f))
        assertEquals(listOf<SunshineGestureEvent>(SunshineGestureEvent.MoveAbsolute(.25f, .25f)), events)
        scene.sendPointerEvent(
            eventType = PointerEventType.Move,
            position = Offset(100f, 150f),
            type = PointerType.Mouse,
            buttons = PointerButtons(),
        )
        scene.render()
        assertEquals(
            listOf<SunshineGestureEvent>(SunshineGestureEvent.MoveAbsolute(.25f, .25f)),
            events,
            "Stationary synthetic Move must not emit a duplicate MoveAbsolute",
        )
    }
}
