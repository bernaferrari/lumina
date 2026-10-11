package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.theme.LuminaTheme
import java.awt.Canvas
import java.awt.event.MouseEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class SessionVideoMouseHoverTest {
    private fun withScene(
        mode: RemotePointerMode = RemotePointerMode.TRACKPAD,
        enabled: Boolean = true,
        focused: Boolean = true,
        toolsOpen: Boolean = false,
        test: (ImageComposeScene, MutableList<Offset>) -> Unit,
    ) {
        val moves = mutableListOf<Offset>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused = focused
                },
            ) {
                LuminaTheme {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            Modifier.fillMaxSize().sessionVideoCanvasGestures(
                                frameWidth = 800,
                                frameHeight = 400,
                                remoteInputEnabled = enabled,
                                collaborationPointerEnabled = false,
                                pointerMode = mode,
                                onAbsoluteMove = { x, y -> moves += Offset(x, y) },
                                onAbsoluteButtonDown = { x, y, button -> if (button == 0) moves += Offset(x, y) },
                            ),
                        )
                        if (toolsOpen) {
                            FineControlToolPanel(400.dp, 400.dp, {}) {
                                Box(Modifier.height(200.dp))
                            }
                        }
                    }
                }
            }
        }
        try {
            repeat(3) {
                Snapshot.sendApplyNotifications()
                scene.render()
            }
            test(scene, moves)
        } finally {
            scene.close()
        }
    }

    private fun ImageComposeScene.move(point: Offset, type: PointerType = PointerType.Mouse) {
        sendPointerEvent(
            PointerEventType.Move,
            point,
            type = type,
            buttons = PointerButtons(),
            nativeEvent = if (type == PointerType.Mouse) {
                MouseEvent(Canvas(), MouseEvent.MOUSE_MOVED, 0L, 0, point.x.toInt(), point.y.toInt(), 0, false)
            } else {
                null
            },
        )
        render()
    }

    @Test fun mouseMovesWithoutPressingInBothTouchPreferences() {
        RemotePointerMode.entries.forEach { mode ->
            withScene(mode) { scene, moves ->
                scene.move(Offset(100f, 150f))
                scene.move(Offset(300f, 250f))
                assertEquals(listOf(Offset(.25f, .25f), Offset(.75f, .75f)), moves)
            }
        }
    }

    @Test fun letterboxAndTouchHoverDoNotMoveRemotePointer() = withScene { scene, moves ->
        scene.move(Offset(200f, 20f))
        scene.move(Offset(100f, 150f), PointerType.Touch)
        assertTrue(moves.isEmpty())
    }

    @Test fun returningFromALocalDialogDoesNotMoveTheRemotePointerUntilActualMotion() = withScene { scene, moves ->
        scene.sendPointerEvent(PointerEventType.Enter, Offset(100f, 150f), type = PointerType.Mouse, buttons = PointerButtons())
        scene.render()
        assertTrue(moves.isEmpty(), "A stationary pointer returning from a local overlay must not steer the host")
        scene.move(Offset(200f, 200f))
        assertEquals(listOf(Offset(.5f, .5f)), moves)
    }

    @Test fun clickingLocalToolsDoesNotPressTheRemoteMouse() = withScene(toolsOpen = true) { scene, moves ->
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(300f, 250f),
            type = PointerType.Mouse,
            buttons = PointerButtons(isPrimaryPressed = true),
        )
        scene.render()
        scene.sendPointerEvent(PointerEventType.Release, Offset(300f, 250f), type = PointerType.Mouse, buttons = PointerButtons())
        scene.render()
        assertTrue(moves.isEmpty())
    }

    @Test fun unavailableBackgroundAndModalControlsDoNotSteerTheHost() {
        for ((enabled, focused, toolsOpen) in listOf(Triple(false, true, false), Triple(true, false, false), Triple(true, true, true))) {
            withScene(enabled = enabled, focused = focused, toolsOpen = toolsOpen) { scene, moves ->
                scene.move(Offset(100f, 150f))
                scene.move(Offset(300f, 250f))
                assertTrue(moves.isEmpty(), "Remote hover must stop for disabled input, a background window, or modal tools")
            }
        }
    }

    @Test fun rightButtonDragKeepsMovingUntilRelease() = withScene { scene, moves ->
        scene.sendPointerEvent(
            PointerEventType.Press,
            Offset(100f, 150f),
            type = PointerType.Mouse,
            buttons = PointerButtons(isSecondaryPressed = true),
        )
        scene.render()
        scene.sendPointerEvent(
            PointerEventType.Move,
            Offset(300f, 250f),
            type = PointerType.Mouse,
            buttons = PointerButtons(isSecondaryPressed = true),
        )
        scene.render()
        assertEquals(listOf(Offset(.75f, .75f)), moves)
    }

    @Test fun activatingTheWindowDoesNotReleaseTheInitiatingDrag() {
        val focused = mutableStateOf(false)
        var releases = 0
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused get() = focused.value
                },
            ) {
                Box(
                    Modifier.fillMaxSize().sessionVideoCanvasGestures(
                        frameWidth = 800,
                        frameHeight = 400,
                        remoteInputEnabled = true,
                        collaborationPointerEnabled = false,
                        pointerMode = RemotePointerMode.TRACKPAD,
                        onAbsoluteButtonUp = { releases++ },
                    ),
                )
            }
        }
        fun draw() {
            repeat(3) {
                Snapshot.sendApplyNotifications()
                scene.render()
            }
        }
        try {
            draw()
            scene.sendPointerEvent(
                PointerEventType.Press,
                Offset(100f, 150f),
                type = PointerType.Mouse,
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            draw()
            focused.value = true
            draw()
            assertEquals(0, releases, "Clicking into the window must keep the remote button down")
            focused.value = false
            draw()
            assertEquals(1, releases, "Leaving the window must release the remote button")
        } finally {
            scene.close()
        }
    }
}
