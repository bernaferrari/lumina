package com.lumina.ui.components.session

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.ViewportPreset
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.platform.sessionDesktopScrollInput
import com.lumina.ui.platform.sessionFocusedHardwareInput
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SessionVideoPictureTest {
    private fun frame(color: Color, timestamp: Long = 1, owner: Long = 1, size: Int = 4, format: PixelFormat = PixelFormat.RGBA) =
        VideoFrame(
            width = size,
            height = size,
            timestampUs = timestamp,
            data = ByteArray(size * size * 4) { index ->
                when (index % 4) {
                    0 -> ((if (format == PixelFormat.BGRA) color.blue else color.red) * 255).toInt().toByte()
                    1 -> (color.green * 255).toInt().toByte()
                    2 -> ((if (format == PixelFormat.BGRA) color.red else color.blue) * 255).toInt().toByte()
                    else -> 255.toByte()
                }
            },
            stride = size * 4,
            format = format,
            nativeSessionGeneration = owner,
        )

    private fun withScene(
        pointerMode: RemotePointerMode = RemotePointerMode.ABSOLUTE,
        hardwareInput: @androidx.compose.runtime.Composable () -> Modifier = { Modifier },
        test: (ImageComposeScene, MutableStateFlow<VideoFrame?>) -> Unit,
    ) {
        val frames = MutableStateFlow<VideoFrame?>(frame(Color.Red))
        val cursors = MutableStateFlow<List<CollaboratorCursor>>(emptyList())
        val scene = ImageComposeScene(200, 200, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused = true
                },
            ) {
                LuminaTheme {
                    RemoteDesktopCanvas(
                        frameFlow = frames,
                        viewportPreset = ViewportPreset.Full,
                        collaboratorCursorFlow = cursors,
                        connectionStatus = ConnectionStatus.CONNECTED,
                        remoteInputEnabled = true,
                        pointerMode = pointerMode,
                        hardwareInput = hardwareInput(),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
        try {
            scene.settle()
            assertEquals(Color.Red, scene.pictureColor())
            test(scene, frames)
        } finally {
            scene.close()
        }
    }

    private fun ImageComposeScene.settle() {
        repeat(4) {
            Snapshot.sendApplyNotifications()
            render().close()
        }
    }

    private fun ImageComposeScene.pictureColor(x: Int = 50, y: Int = 50): Color = render().use { image ->
        image.toComposeImageBitmap().toPixelMap()[x, y]
    }

    @Test fun repeatedFramesAndResizedBgraReplacementDrawTheirCurrentPixels() = withScene { scene, frames ->
        frames.value = frame(Color.Blue, timestamp = 2)
        scene.settle()
        assertEquals(Color.Blue, scene.pictureColor())
        frames.value = frame(Color.Green, timestamp = 3, format = PixelFormat.BGRA)
        scene.settle()
        assertEquals(Color.Green, scene.pictureColor())
        frames.value = frame(Color.Blue, timestamp = 3, owner = 2, size = 8, format = PixelFormat.BGRA)
        scene.settle()
        assertEquals(Color.Blue, scene.pictureColor())
    }

    @Test fun replacementOwnerWithSameTimestampShowsItsOwnPixels() = withScene { scene, frames ->
        frames.value = frame(Color.Blue, owner = 2)
        scene.settle()
        assertEquals(Color.Blue, scene.pictureColor())
    }

    @Test fun temporarilyInvalidFrameKeepsTheLastCompatiblePicture() = withScene { scene, frames ->
        frames.value = frame(Color.Blue, timestamp = 2).copy(stride = 15)
        scene.settle()
        assertEquals(Color.Red, scene.pictureColor())
        frames.value = frame(Color.Blue, timestamp = 3)
        scene.settle()
        assertEquals(Color.Blue, scene.pictureColor())
    }

    @Test fun invalidReplacementOwnerCannotKeepThePreviousOwnersPicture() = withScene { scene, frames ->
        frames.value = frame(Color.Blue, timestamp = 2, owner = 2).copy(stride = 15)
        scene.settle()
        assertNotEquals(Color.Red, scene.pictureColor(), "Invalid replacement-owner pixels must not show the previous owner")
        frames.value = frame(Color.Blue, timestamp = 3, owner = 2)
        scene.settle()
        assertEquals(Color.Blue, scene.pictureColor())
    }

    @Test fun pointerMovementAndClickKeepThePictureVisible() = withScene { scene, _ ->
        for (type in listOf(PointerEventType.Move, PointerEventType.Press, PointerEventType.Release)) {
            scene.sendPointerEvent(
                type,
                Offset(100f, 100f),
                type = PointerType.Mouse,
                buttons = PointerButtons(isPrimaryPressed = type == PointerEventType.Press),
            )
            scene.settle()
            assertEquals(Color.Red, scene.pictureColor())
        }
    }

    @Test fun desktopTrackpadPreferenceDoesNotPaintAFakeCenterCursor() = withScene(RemotePointerMode.TRACKPAD) { scene, _ ->
        assertEquals(Color.Red, scene.pictureColor(100, 100))
    }

    @Test fun physicalVideoClickFocusesKeyboardAndWheelReachesItsAncestor() {
        val keys = mutableListOf<Key>()
        val scrolls = mutableListOf<Pair<Float, Float>>()
        withScene(hardwareInput = {
            Modifier.sessionFocusedHardwareInput({}) { event ->
                if (event.type == KeyEventType.KeyDown) keys += event.key
                true
            }.sessionDesktopScrollInput(true, false) { x, y -> scrolls += x to y }
        }) { scene, _ ->
            scene.sendPointerEvent(
                PointerEventType.Press,
                Offset(100f, 100f),
                type = PointerType.Mouse,
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            scene.sendPointerEvent(
                PointerEventType.Release,
                Offset(100f, 100f),
                type = PointerType.Mouse,
                buttons = PointerButtons(),
            )
            scene.settle()
            scene.sendKeyEvent(KeyEvent(Key.A, KeyEventType.KeyDown))
            scene.sendPointerEvent(
                PointerEventType.Scroll,
                Offset(100f, 100f),
                type = PointerType.Mouse,
                scrollDelta = Offset(0f, 1f),
            )
            scene.settle()
            assertEquals(listOf(Key.A), keys)
            assertEquals(listOf(0f to 1f), scrolls)
        }
    }
}
