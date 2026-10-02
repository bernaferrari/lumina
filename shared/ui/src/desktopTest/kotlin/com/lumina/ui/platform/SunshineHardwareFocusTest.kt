package com.lumina.ui.platform

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.*
import java.awt.event.KeyEvent as AwtKeyEvent

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SunshineHardwareFocusTest {
    @Test fun remoteFocusRoutesKeysAndLocalSearchReleasesAndIsolatesThem() {
        val events = mutableListOf<SunshineInputEvent>()
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            var search by remember { mutableStateOf("") }
            Column {
                Box(Modifier.size(200.dp).sunshineHardwareInput(true, "window-a", events::add).semantics { contentDescription = "remote" })
                BasicTextField(search, { search = it }, Modifier.size(200.dp, 48.dp).semantics { contentDescription = "search" })
            }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render()
        }
        fun click(name: String) {
            val point = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true }.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Mouse)
            draw()
        }
        fun key(type: Int, code: Int, char: Char = AwtKeyEvent.CHAR_UNDEFINED) {
            scene.sendKeyEvent(
                KeyEvent(
                    key = when (code) {
                        AwtKeyEvent.VK_A -> Key.A
                        AwtKeyEvent.VK_B -> Key.B
                        else -> Key.DirectionRight
                    },
                    type = if (type == AwtKeyEvent.KEY_PRESSED) KeyEventType.KeyDown else KeyEventType.KeyUp,
                    codePoint = char.code,
                ),
            )
            draw()
        }
        try {
            draw()
            click("remote")
            key(AwtKeyEvent.KEY_PRESSED, AwtKeyEvent.VK_A, 'a')
            key(AwtKeyEvent.KEY_RELEASED, AwtKeyEvent.VK_A, 'a')
            key(AwtKeyEvent.KEY_PRESSED, AwtKeyEvent.VK_RIGHT)
            assertEquals(
                listOf<SunshineInputEvent>(
                    SunshineInputEvent.Key(0x41, true),
                    SunshineInputEvent.Key(0x41, false),
                    SunshineInputEvent.Key(0x27, true),
                ),
                events,
            )
            click("search")
            assertEquals(SunshineInputEvent.Key(0x27, false), events.last())
            val localStart = events.size
            key(AwtKeyEvent.KEY_PRESSED, AwtKeyEvent.VK_B, 'b')
            key(AwtKeyEvent.KEY_RELEASED, AwtKeyEvent.VK_B, 'b')
            assertEquals(localStart, events.size, "Local search must not send remote keys")
        } finally {
            scene.close()
        }
    }
}
