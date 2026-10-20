package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.ui.res.Res
import com.lumina.ui.res.fine_close_windows
import com.lumina.ui.res.msg_viewport
import com.lumina.ui.res.session_floating_windows_panel
import com.lumina.ui.res.session_open
import com.lumina.ui.res.session_pin_windows_panel_to_left
import com.lumina.ui.res.session_pinned_windows_panel
import com.lumina.ui.res.session_unpin_windows_panel
import com.lumina.ui.res.session_windows
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class PinnedWindowsPanelTest {
    private var frameTimeNs = System.nanoTime()
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.named(name: String) = config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true
    private fun ImageComposeScene.draw(name: String? = null) {
        Snapshot.sendApplyNotifications()
        repeat(20) {
            frameTimeNs += 16_000_000L
            render(frameTimeNs)
        }
        if (name != null) {
            File("build/outputs/fine-control/$name.png").apply {
                parentFile.mkdirs()
                writeBytes(render().encodeToData()!!.bytes)
            }
        }
    }
    private fun ImageComposeScene.activate(label: String) {
        nodes().single {
            (it.named(label) || it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true) &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }.config[SemanticsActions.OnClick].action!!.invoke()
        draw()
    }

    @Test fun pinUsesRealLeftSidebarAndPointerMappingFollowsRemainingVideoBounds() {
        for (width in listOf(840, 1280)) {
            var pinned by mutableStateOf(false)
            val presses = mutableListOf<Pair<Float, Float>>()
            val actions = mutableListOf<DesktopCompanionAction>()
            val scene = ImageComposeScene(width, 800, Density(1f)) {
                LuminaTheme(darkTheme = true) {
                    SessionControlDeck(
                        visible = true, snapshot = fineControlFixture(), loading = false, errorMessage = null,
                        watchOnly = false, onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = actions::add,
                        fullScreen = true, sessionInputAvailable = true,
                        windowsPinned = pinned, onWindowsPinnedChange = { pinned = it },
                        nativeVideo = NativeDeckVideo(
                            enabled = true, changing = false, live = true, connected = true, error = null,
                            width = 1920, height = 1080, touchMode = false, audioSupported = false, audioEnabled = false,
                            onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {},
                            surface = {
                                Box(
                                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
                                        .sessionVideoMouseInput(
                                            1920,
                                            1080,
                                            true,
                                            { _, _ -> },
                                            { x, y, _ -> presses += x to y },
                                            {},
                                            { _, _, _ -> },
                                        )
                                        .semantics { contentDescription = "Native picture viewport" },
                                )
                            },
                        ),
                    )
                }
            }
            fun picture() = scene.nodes().single { it.named(l10n(Res.string.msg_viewport, "Native picture")) }.boundsInRoot
            fun clickPictureCenter() {
                val point = picture().center
                scene.sendPointerEvent(
                    PointerEventType.Press,
                    point,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isPrimaryPressed = true),
                )
                scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Mouse, buttons = PointerButtons())
                scene.draw()
                assertEquals(.5f, presses.last().first, .001f)
                assertEquals(.5f, presses.last().second, .001f)
            }
            try {
                scene.draw()
                val original = picture()
                clickPictureCenter()
                scene.activate(l10n(Res.string.session_windows))
                scene.activate(l10n(Res.string.session_pin_windows_panel_to_left))
                scene.draw("windows-pinned-$width")
                assertTrue(pinned)
                val panel = scene.nodes().single { it.named(l10n(Res.string.session_pinned_windows_panel)) }.boundsInRoot
                val video = picture()
                assertEquals(0f, panel.left)
                assertEquals(300f, panel.width, 1f)
                assertTrue(video.left >= panel.right, "Pinned sidebar must occupy layout width, not cover the video")
                assertEquals(original.right, video.right, 1f)
                assertEquals(original.top, video.top, 1f)
                assertTrue(video.width < original.width - 290f)
                clickPictureCenter()
                val count = presses.size
                val unpin = scene.nodes().single { it.named(l10n(Res.string.session_unpin_windows_panel)) }.boundsInRoot.center
                scene.sendPointerEvent(PointerEventType.Press, unpin, type = PointerType.Mouse)
                scene.sendPointerEvent(PointerEventType.Release, unpin, type = PointerType.Mouse)
                scene.draw()
                assertFalse(pinned)
                assertEquals(count, presses.size, "Local sidebar controls cannot send a remote click")
                assertEquals(original, picture(), "Unpin restores full video width behind the floating sidebar")
                val floating = scene.nodes().single { it.named(l10n(Res.string.session_floating_windows_panel)) }.boundsInRoot
                assertEquals(12f, floating.left, 1f)
                assertEquals(64f, floating.top, 1f)
                assertEquals(300f, floating.width, 1f)
                assertTrue(floating.right < width / 2f, "Unpin must retain left placement rather than open a centered modal")
                scene.draw("windows-unpinned-$width")
                val terminal = scene.nodes().single {
                    it.named(l10n(Res.string.session_open, "Project terminal", "Ghostty"))
                }.boundsInRoot.center
                scene.sendPointerEvent(
                    PointerEventType.Press,
                    terminal,
                    type = PointerType.Mouse,
                    buttons = PointerButtons(isPrimaryPressed = true),
                )
                scene.sendPointerEvent(PointerEventType.Release, terminal, type = PointerType.Mouse, buttons = PointerButtons())
                scene.draw()
                assertEquals("focus_window", actions.last().type)
                assertEquals("b", actions.last().target)
                assertEquals(count, presses.size, "A floating window selection cannot send a remote video click")
                scene.activate(l10n(Res.string.fine_close_windows))
                assertEquals(original, picture())
            } finally {
                scene.close()
            }
        }
    }
}
