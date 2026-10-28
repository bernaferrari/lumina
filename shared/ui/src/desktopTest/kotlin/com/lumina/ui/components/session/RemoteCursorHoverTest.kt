@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerIconService
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalPointerIconService
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.ViewportPreset
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.RemoteCursor
import com.lumina.engine.protocol.RemoteCursorShape
import com.lumina.engine.protocol.VideoFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class RemoteCursorHoverTest {
    @Test fun embeddedCursorHidesOnlyOverTheFocusedLiveImageAndResetsForReplacementConnections() {
        val frames = MutableStateFlow<VideoFrame?>(VideoFrame(400, 200, 1, ByteArray(400 * 200 * 4), 1600))
        var embedded by mutableStateOf(false)
        var status by mutableStateOf(ConnectionStatus.CONNECTED)
        var focused by mutableStateOf(true)
        var inputEnabled by mutableStateOf(true)
        var applied: PointerIcon? = null
        val service = object : PointerIconService {
            override fun getStylusHoverIcon(): PointerIcon? = null
            override fun setStylusHoverIcon(value: PointerIcon?) = Unit
            override fun getIcon() = applied
            override fun setIcon(value: PointerIcon?) {
                applied = value
            }
        }
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalPointerIconService provides service,
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused get() = focused
                },
            ) {
                RemoteDesktopCanvas(
                    frameFlow = frames,
                    viewportPreset = ViewportPreset.Full,
                    collaboratorCursorFlow = MutableStateFlow<List<CollaboratorCursor>>(emptyList()),
                    connectionStatus = status,
                    remoteInputEnabled = inputEnabled,
                    embeddedCursor = embedded,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        fun settle() {
            repeat(6) {
                Snapshot.sendApplyNotifications()
                scene.render().close()
            }
        }
        fun move(x: Float, y: Float) {
            scene.sendPointerEvent(PointerEventType.Move, Offset(x, y), type = PointerType.Mouse)
            settle()
        }
        fun restored() {
            assertTrue(applied == null || applied == PointerIcon.Default, "The local system cursor must be restored")
        }
        try {
            settle()
            move(200f, 200f)
            restored() // No declaration and no shape is never inferred as embedded.
            embedded = true
            settle()
            val hidden = assertNotNull(applied)
            assertNotEquals(PointerIcon.Default, hidden)
            move(200f, 20f)
            restored() // Letterbox / local chrome.
            move(200f, 200f)
            assertTrue(applied == hidden)
            focused = false
            settle()
            restored()
            focused = true
            settle()
            assertTrue(applied == hidden)
            inputEnabled = false
            settle()
            restored()
            inputEnabled = true
            settle()
            status = ConnectionStatus.RECONNECTING
            settle()
            restored()
            embedded = false
            status = ConnectionStatus.CONNECTED
            settle()
            restored()
            embedded = true
            settle()
            assertTrue(applied == hidden)
            frames.value = null
            settle()
            move(200f, 200f)
            restored()
        } finally {
            scene.close()
        }
    }

    @Test fun hostShapeReturnsToArrowWithoutAnotherLocalMouseEvent() {
        fun shape(channel: Int) = RemoteCursorShape(
            24,
            24,
            0,
            0,
            ByteArray(24 * 24 * 4) {
                if (it % 4 == channel || it % 4 == 3) -1 else 0
            },
        )
        val arrow = shape(0)
        val text = shape(1)
        val cursors = MutableStateFlow<RemoteCursor?>(RemoteCursor(0, true, .5f, .5f, arrow))
        var applied: PointerIcon? = null
        val service = object : PointerIconService {
            override fun getStylusHoverIcon(): PointerIcon? = null
            override fun setStylusHoverIcon(value: PointerIcon?) = Unit
            override fun getIcon() = applied
            override fun setIcon(value: PointerIcon?) {
                applied = value
            }
        }
        val scene = ImageComposeScene(400, 400, Density(1f)) {
            CompositionLocalProvider(
                LocalPointerIconService provides service,
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused = true
                },
            ) {
                Box(Modifier.fillMaxSize().remoteCursorPresentation(cursors, 400, 400, true))
            }
        }
        fun settle() {
            repeat(5) {
                Snapshot.sendApplyNotifications()
                scene.render().close()
            }
        }
        try {
            settle()
            scene.sendPointerEvent(PointerEventType.Move, Offset(200f, 200f), type = PointerType.Mouse)
            settle()
            val normal = assertNotNull(applied)
            assertNotEquals(PointerIcon.Default, normal)
            cursors.value = cursors.value!!.copy(shape = text)
            settle()
            assertNotEquals(normal, applied, "The text cursor must replace the arrow")
            val textIcon = applied
            cursors.value = cursors.value!!.copy(shape = arrow)
            settle()
            assertNotEquals(textIcon, applied, "Leaving the text field must replace the text cursor without local motion")
            assertNotEquals(PointerIcon.Default, applied)
        } finally {
            scene.close()
        }
    }
}
