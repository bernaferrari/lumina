package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalComposeUiApi::class)
class SessionVideoPhysicalButtonsTest {
    @Test fun simultaneousButtonsKeepIndependentOwnershipAndFinalDragCoordinates() {
        val buttons = mutableListOf<Pair<Int, Boolean>>()
        val moves = mutableListOf<Offset>()
        val focused = mutableStateOf(true)
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused get() = focused.value
                },
            ) {
                Box(
                    Modifier.fillMaxSize().sessionVideoMouseInput(
                        800,
                        400,
                        true,
                        onMove = { x, y -> moves += Offset(x, y) },
                        onButtonDown = { _, _, button -> buttons += button to true },
                        onButtonUp = { buttons += it to false },
                        onPointerMove = { _, _, _ -> },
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
        fun send(type: PointerEventType, point: Offset, pressed: PointerButtons) {
            scene.sendPointerEvent(type, point, type = PointerType.Mouse, buttons = pressed)
            draw()
        }
        try {
            draw()
            send(PointerEventType.Press, Offset(100f, 150f), PointerButtons(isPrimaryPressed = true))
            send(
                PointerEventType.Press,
                Offset(100f, 150f),
                PointerButtons(isPrimaryPressed = true, isSecondaryPressed = true, isTertiaryPressed = true),
            )
            send(PointerEventType.Release, Offset(200f, 225f), PointerButtons(isTertiaryPressed = true))
            assertEquals(listOf(0 to true, 1 to true, 2 to true, 0 to false, 1 to false), buttons)
            assertEquals(listOf(Offset(.5f, .625f)), moves)
            send(PointerEventType.Move, Offset(450f, 450f), PointerButtons(isTertiaryPressed = true))
            assertEquals(Offset(1f, 1f), moves.last(), "Dragging beyond the video must clamp to its edge")
            focused.value = false
            draw()
            assertEquals(2 to false, buttons.last(), "Window focus loss must release middle-button drags too")
            send(PointerEventType.Release, Offset(450f, 450f), PointerButtons())
            assertEquals(6, buttons.size, "Late physical releases must not release a button twice")
        } finally {
            scene.close()
        }
    }
}
