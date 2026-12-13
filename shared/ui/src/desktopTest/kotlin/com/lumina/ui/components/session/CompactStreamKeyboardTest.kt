package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.ViewportPreset
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.sunshine.*
import com.lumina.ui.platform.SessionDesktopKeys
import com.lumina.ui.platform.composeKeyCode
import com.lumina.ui.platform.sessionFocusedHardwareInput
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_keyboard
import com.lumina.ui.res.companion_close_keyboard
import com.lumina.ui.res.fine_compose_text
import com.lumina.ui.res.fine_remote_keyboard
import com.lumina.ui.res.on_screen_keyboard
import com.lumina.ui.res.session_arrow_down
import com.lumina.ui.res.session_arrow_left
import com.lumina.ui.res.session_arrow_right
import com.lumina.ui.res.session_arrow_up
import com.lumina.ui.res.session_backspace
import com.lumina.ui.res.session_enter
import com.lumina.ui.res.sui_key_ctrl
import com.lumina.ui.res.sui_key_space
import com.lumina.ui.res.sui_key_super
import com.lumina.ui.res.ui_remote_desktop_video_3d41ec
import com.lumina.ui.res.ui_view_69bd4e
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class CompactStreamKeyboardTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.named(value: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true
    private fun SemanticsNode.text(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun ImageComposeScene.draw(name: String? = null) {
        Snapshot.sendApplyNotifications()
        repeat(4) { render(System.nanoTime() + it * 16_000_000L) }
        if (name != null) {
            File("build/outputs/fine-control/$name.png").apply {
                parentFile.mkdirs()
                writeBytes(render().encodeToData()!!.bytes)
            }
        }
    }
    private fun ImageComposeScene.activate(label: String) {
        if (label == l10n(Res.string.common_keyboard) &&
            nodes().none {
                descendants(it).any { child -> child.named(label) || child.text(label) } &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
        ) {
            activate("More")
            activate(l10n(Res.string.ui_view_69bd4e))
            activate(l10n(Res.string.on_screen_keyboard))
            return
        }
        (
            nodes().singleOrNull {
                descendants(it).any { child -> child.named(label) || child.text(label) } &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
                ?: error("Missing $label among " + nodes().map { it.config.toString() })
            )
            .config[SemanticsActions.OnClick].action!!.invoke()
        draw()
    }
    private fun ImageComposeScene.remoteKey(key: Key, type: KeyEventType, char: Char = '\uFFFF') {
        sendKeyEvent(KeyEvent(key = key, type = type, codePoint = char.code))
        draw()
    }

    @Test fun laptopLayoutIsBoundedAndClosesWithoutLeavingAMinimizedStrip() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        var visible by mutableStateOf(true)
        val scene = ImageComposeScene(440, 180, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionStreamKeyboard(visible, "", {}, { visible = false }, {}, onChord = batches::add, targetLabel = "192.168.18.205")
            }
        }
        try {
            scene.draw("compact-keyboard-expanded")
            val panel = scene.nodes().single { it.named(l10n(Res.string.fine_remote_keyboard)) }.boundsInRoot
            assertTrue(panel.width <= 440f && panel.height <= 180f)
            assertFalse(scene.nodes().any { it.text("· 192.168.18.205") || it.text("Connected") })
            val up = scene.nodes().single { it.named(l10n(Res.string.session_arrow_up)) }.boundsInRoot
            val down = scene.nodes().single { it.named(l10n(Res.string.session_arrow_down)) }.boundsInRoot
            assertEquals(up.center.y, down.center.y, 1f)
            assertTrue(up.right <= down.left && down.bottom <= panel.bottom)
            scene.activate(l10n(Res.string.sui_key_ctrl))
            scene.activate(l10n(Res.string.session_arrow_right))
            assertEquals(streamKeyChord(0x27, setOf(0xA2)), batches.single())
            assertFalse(scene.nodes().any { it.named("Minimize keyboard") })
            scene.activate(l10n(Res.string.companion_close_keyboard))
            scene.draw("compact-keyboard-closed")
            assertFalse(
                scene.nodes().any {
                    it.named(l10n(Res.string.fine_remote_keyboard)) || it.named(l10n(Res.string.session_arrow_up))
                },
            )
            visible = true
            scene.draw()
            assertTrue(scene.nodes().any { it.named(l10n(Res.string.session_arrow_up)) })
        } finally {
            scene.close()
        }
    }

    @Test fun navigationFitsOneRowWithClickableTouchTargetsAtEveryPanelWidth() {
        for (width in listOf(320, 348, 360, 390, 428, 440)) {
            val batches = mutableListOf<List<SunshineInputEvent>>()
            val scene = ImageComposeScene(width, 280, Density(1f)) {
                LuminaTheme(darkTheme = true) {
                    CompanionStreamKeyboard(true, "", {}, {}, {}, onChord = batches::add)
                }
            }
            try {
                scene.draw("compact-keyboard-$width")
                val keys = listOf(
                    l10n(Res.string.session_arrow_up),
                    l10n(Res.string.session_arrow_left),
                    l10n(Res.string.session_arrow_down),
                    l10n(Res.string.session_arrow_right),
                    l10n(Res.string.session_backspace),
                    l10n(Res.string.session_enter),
                )
                    .associateWith { name -> scene.nodes().single { it.named(name) }.boundsInRoot }
                val panel = scene.nodes().single { it.named(l10n(Res.string.fine_remote_keyboard)) }.boundsInRoot
                val maxHeight = if (width >= 348) 166f else 214f
                assertTrue(panel.height <= maxHeight, "Keyboard takes ${panel.height} dp at $width dp")
                val space = scene.nodes().single { it.named(l10n(Res.string.sui_key_space)) }.boundsInRoot
                assertTrue(space.width >= 48f && space.height >= 48f && space.bottom <= keys.getValue("Arrow left").top)
                scene.activate(l10n(Res.string.sui_key_super))
                scene.activate(l10n(Res.string.sui_key_space))
                assertEquals(streamKeyChord(0x20, setOf(0x5B)), batches.single())
                val up = keys.getValue("Arrow up")
                val down = keys.getValue("Arrow down")
                assertEquals(up.center.y, down.center.y, 1f)
                assertTrue(keys.getValue("Arrow left").right <= up.left)
                assertTrue(up.right <= down.left)
                assertTrue(down.right <= keys.getValue("Arrow right").left)
                assertEquals(down.center.y, keys.getValue("Arrow left").center.y, 1f)
                assertEquals(down.center.y, keys.getValue("Arrow right").center.y, 1f)
                assertTrue(keys.getValue("Enter").bottom <= keys.getValue("Backspace").top)
                keys.forEach { (name, bounds) ->
                    assertTrue(bounds.width >= 48f && bounds.height >= 48f, "$name needs a full touch target at $width dp")
                    assertTrue(bounds.left >= 0f && bounds.right <= width && bounds.bottom <= 280f, "$name must be visible at $width dp")
                }
                for ((name, code) in listOf(
                    "Arrow up" to 0x26,
                    "Arrow left" to 0x25,
                    "Arrow down" to 0x28,
                    "Arrow right" to 0x27,
                    "Backspace" to 0x08,
                    "Enter" to 0x0D,
                )) {
                    val point = keys.getValue(name).center
                    scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Mouse)
                    scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Mouse)
                    scene.draw()
                    assertEquals(streamKeyChord(code), batches.last(), "$name must send its key at $width dp")
                }
            } finally {
                scene.close()
            }
        }
    }

    @Test fun physicalTypingHidesFloatingPanelAndStillSendsMatchingRelease() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        var keyboardRequest by androidx.compose.runtime.mutableIntStateOf(0)
        val scene = ImageComposeScene(960, 600, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionLiveRemote(
                    snapshot = fineControlFixture(), enabled = true, invoke = {}, controller = null,
                    stream = SunshineStreamState(), videoWanted = false, literalInputEnabled = true,
                    sessionInputAvailable = true, onSessionInput = batches::add,
                    paired = true, pairing = false, pairingPin = null, host = "192.168.18.205", error = null,
                    onRetry = {}, onPair = {}, onCancelPair = {}, mode = SunshinePointerMode.Touch, fitRequest = 0,
                    keyboardRequest = keyboardRequest,
                    videoSurface = { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) },
                )
            }
        }
        fun focusVideo() {
            val video = scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot
            val point = Offset(video.left + 80f, video.top + 80f)
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Mouse)
            scene.draw()
        }
        try {
            scene.draw()
            focusVideo()
            keyboardRequest++
            scene.draw()
            val expanded = scene.nodes().single { it.named(l10n(Res.string.fine_remote_keyboard)) }.boundsInRoot
            assertTrue(expanded.width <= 440f && expanded.right > 930f && expanded.bottom > 570f)
            val videoBounds = scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot
            batches.clear()
            scene.remoteKey(Key.DirectionRight, KeyEventType.KeyDown)
            scene.remoteKey(Key.DirectionRight, KeyEventType.KeyUp)
            assertEquals(listOf(SunshineInputEvent.Key(0x27, true), SunshineInputEvent.Key(0x27, false)), batches.flatten())
            assertFalse(scene.nodes().any { it.named(l10n(Res.string.session_arrow_up)) })
            assertEquals(videoBounds, scene.nodes().single { it.named(l10n(Res.string.ui_remote_desktop_video_3d41ec)) }.boundsInRoot)
            assertFalse(scene.nodes().any { it.named(l10n(Res.string.fine_remote_keyboard)) })
            scene.draw("compact-keyboard-floating-closed")
            keyboardRequest++
            scene.draw()
            scene.activate(l10n(Res.string.fine_compose_text))
            assertTrue(
                scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.EditableText) != null &&
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                },
                "Opening Send text must focus its local editor",
            )
            batches.clear()
            scene.remoteKey(Key.B, KeyEventType.KeyDown, 'b')
            scene.remoteKey(Key.B, KeyEventType.KeyUp, 'b')
            assertTrue(batches.isEmpty(), "Local composed text must never leak into remote hardware input")
            focusVideo()
            assertFalse(
                scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.EditableText) != null &&
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                },
                "Returning to the picture must not steal focus for live typing",
            )
            batches.clear()
            scene.remoteKey(Key.A, KeyEventType.KeyDown, 'a')
            scene.remoteKey(Key.A, KeyEventType.KeyUp, 'a')
            scene.remoteKey(Key.DirectionRight, KeyEventType.KeyDown)
            scene.remoteKey(Key.DirectionRight, KeyEventType.KeyUp)
            assertEquals(
                listOf(
                    SunshineInputEvent.Key(0x41, true),
                    SunshineInputEvent.Key(0x41, false),
                    SunshineInputEvent.Key(0x27, true),
                    SunshineInputEvent.Key(0x27, false),
                ),
                batches.flatten(),
            )
        } finally {
            scene.close()
        }
    }

    @Test fun nativePhysicalTypingHidesFloatingPanelWithoutHidingForLocalKeycapsOrComposer() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        var keyboardRequest by androidx.compose.runtime.mutableIntStateOf(0)
        val frames = MutableStateFlow<VideoFrame?>(null)
        val cursors = MutableStateFlow<List<CollaboratorCursor>>(emptyList())
        val keys = SessionDesktopKeys(
            sendKey = { code, pressed -> batches += listOf(SunshineInputEvent.Key(code, pressed)) },
            sendText = { text -> batches += listOf(SunshineInputEvent.Text(text)) },
        )
        val scene = ImageComposeScene(960, 600, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionLiveRemote(
                    snapshot = fineControlFixture(), enabled = true, invoke = {}, controller = null,
                    stream = SunshineStreamState(), videoWanted = true, literalInputEnabled = true,
                    sessionInputAvailable = true, onSessionInput = batches::add,
                    paired = true, pairing = false, pairingPin = null, host = "native-host", error = null,
                    onRetry = {}, onPair = {}, onCancelPair = {}, mode = SunshinePointerMode.Touch, fitRequest = 0,
                    keyboardRequest = keyboardRequest,
                    nativeVideo = NativeDeckVideo(
                        enabled = true, changing = false, live = true, connected = true, error = null,
                        width = 1280, height = 720, touchMode = true, audioSupported = false, audioEnabled = false,
                        onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {},
                        surface = { onPhysicalKeyDown ->
                            RemoteDesktopCanvas(
                                frameFlow = frames,
                                viewportPreset = ViewportPreset.Full,
                                collaboratorCursorFlow = cursors,
                                connectionStatus = ConnectionStatus.CONNECTED,
                                remoteInputEnabled = true,
                                onPhysicalKeyDown = onPhysicalKeyDown,
                                hardwareInput = Modifier.sessionFocusedHardwareInput(keys::releaseAll) { event ->
                                    val code = composeKeyCode(event.key.nativeKeyCode)
                                    when (event.type) {
                                        KeyEventType.KeyDown -> keys.press(code, null)
                                        KeyEventType.KeyUp -> keys.release(code)
                                    }
                                    code != 0
                                },
                                modifier = Modifier.fillMaxSize().semantics { testTag = "native-keyboard-video" },
                            )
                        },
                    ),
                )
            }
        }
        fun videoBounds() = scene.nodes().single {
            it.config.getOrNull(SemanticsProperties.TestTag) == "native-keyboard-video"
        }.boundsInRoot
        fun focusVideo() {
            val video = videoBounds()
            val point = Offset(video.left + 80f, video.top + 80f)
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Mouse)
            scene.draw()
        }
        try {
            scene.draw()
            focusVideo()
            keyboardRequest++
            scene.draw()
            val video = videoBounds()
            val keycap = scene.nodes().single { it.named(l10n(Res.string.session_arrow_right)) }.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, keycap, type = PointerType.Mouse)
            scene.sendPointerEvent(PointerEventType.Release, keycap, type = PointerType.Mouse)
            scene.draw()
            assertEquals(streamKeyChord(0x27), batches.single(), "A keycap dispatches one chord")
            assertTrue(
                scene.nodes().any {
                    it.named(l10n(Res.string.fine_remote_keyboard))
                },
                "On-screen keycaps must keep the keyboard open",
            )
            focusVideo()
            batches.clear()
            scene.remoteKey(Key.DirectionRight, KeyEventType.KeyDown)
            scene.remoteKey(Key.DirectionRight, KeyEventType.KeyUp)
            assertEquals(listOf(SunshineInputEvent.Key(0x27, true), SunshineInputEvent.Key(0x27, false)), batches.flatten())
            assertFalse(
                scene.nodes().any {
                    it.named(l10n(Res.string.fine_remote_keyboard))
                },
                "Physical native typing must hide the floating panel",
            )
            assertEquals(video, videoBounds(), "Hiding keyboard must not change video bounds")
            keyboardRequest++
            scene.draw()
            scene.activate(l10n(Res.string.fine_compose_text))
            batches.clear()
            scene.remoteKey(Key.B, KeyEventType.KeyDown, 'b')
            scene.remoteKey(Key.B, KeyEventType.KeyUp, 'b')
            assertTrue(batches.isEmpty(), "Local composer typing must not reach native hardware input")
            assertTrue(
                scene.nodes().any {
                    it.named(l10n(Res.string.fine_remote_keyboard))
                },
                "Local composer typing must keep its panel open",
            )
            focusVideo()
            assertFalse(
                scene.nodes().any {
                    it.config.getOrNull(SemanticsProperties.EditableText) != null &&
                        it.config.getOrNull(SemanticsProperties.Focused) == true
                },
                "Returning to the picture must not steal focus for live typing",
            )
            batches.clear()
            scene.remoteKey(Key.DirectionLeft, KeyEventType.KeyDown)
            scene.remoteKey(Key.DirectionLeft, KeyEventType.KeyUp)
            assertEquals(listOf(SunshineInputEvent.Key(0x25, true), SunshineInputEvent.Key(0x25, false)), batches.flatten())
            assertFalse(scene.nodes().any { it.named(l10n(Res.string.fine_remote_keyboard)) })
            assertEquals(video, videoBounds())
        } finally {
            scene.close()
        }
    }
}
