package com.lumina.ui.platform

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SessionHardwareFocusTest {
    @Test fun clickedVideoReceivesKeysAndLocalSearchDoesNot() {
        val keys = mutableListOf<Key>()
        var focusLost = 0
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            var text by remember { mutableStateOf("") }
            Column {
                Box(
                    Modifier.size(200.dp).sessionFocusedHardwareInput({ focusLost++ }) {
                        if (it.type == KeyEventType.KeyDown) keys += it.key
                        true
                    },
                )
                BasicTextField(text, { text = it }, Modifier.size(200.dp, 48.dp))
            }
        }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render()
        }
        fun click(y: Float) {
            scene.sendPointerEvent(PointerEventType.Press, Offset(50f, y), type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, Offset(50f, y), type = PointerType.Mouse)
            draw()
        }
        fun key(value: Key) {
            scene.sendKeyEvent(KeyEvent(value, KeyEventType.KeyDown))
            draw()
        }
        try {
            draw()
            click(50f)
            key(Key.A)
            assertEquals(listOf(Key.A), keys)
            val before = focusLost
            click(220f)
            assertTrue(focusLost > before, "Moving to local input must release remote modifiers")
            key(Key.B)
            assertEquals(listOf(Key.A), keys, "Local typing must not reach the remote video")
            click(50f)
            key(Key.C)
            assertEquals(listOf(Key.A, Key.C), keys)
        } finally {
            scene.close()
        }
    }

    @Test fun losingWindowFocusReleasesKeysWithoutChangingComponentFocus() {
        val focused = mutableStateOf(true)
        var focusLost = 0
        val keys = mutableListOf<Key>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused get() = focused.value
                },
            ) {
                Box(
                    Modifier.fillMaxSize().sessionFocusedHardwareInput({ focusLost++ }) {
                        keys += it.key
                        true
                    },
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
            scene.sendPointerEvent(PointerEventType.Press, Offset(50f, 50f), type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, Offset(50f, 50f), type = PointerType.Mouse)
            draw()
            scene.sendKeyEvent(KeyEvent(Key.CtrlLeft, KeyEventType.KeyDown))
            val before = focusLost
            focused.value = false
            draw()
            assertTrue(focusLost > before, "Switching apps must release remote held keys")
            scene.sendKeyEvent(KeyEvent(Key.A, KeyEventType.KeyDown))
            assertEquals(listOf(Key.CtrlLeft), keys, "An inactive window must not send keys")
        } finally {
            scene.close()
        }
    }
}
