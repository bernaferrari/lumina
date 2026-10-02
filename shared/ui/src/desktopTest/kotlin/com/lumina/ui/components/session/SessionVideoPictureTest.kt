package com.lumina.ui.components.session

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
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
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalComposeUiApi::class)
class SessionVideoPictureTest {
    private fun frame(color: Color, timestamp: Long = 1, owner: Long = 1) = VideoFrame(
        width = 4,
        height = 4,
        timestampUs = timestamp,
        data = ByteArray(64) { index ->
            when (index % 4) {
                0 -> (color.red * 255).toInt().toByte()
                1 -> (color.green * 255).toInt().toByte()
                2 -> (color.blue * 255).toInt().toByte()
                else -> 255.toByte()
            }
        },
        stride = 16,
        nativeSessionGeneration = owner,
    )

    private fun withScene(
        pointerMode: RemotePointerMode = RemotePointerMode.ABSOLUTE,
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
}
