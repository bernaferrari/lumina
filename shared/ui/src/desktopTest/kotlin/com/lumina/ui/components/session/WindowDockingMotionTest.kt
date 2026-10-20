package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.DisposableEffect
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
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_pin_windows_panel_to_left
import com.lumina.ui.res.session_unpin_windows_panel
import com.lumina.ui.res.session_windows
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class WindowDockingMotionTest {
    private class Fixture(reduceMotion: Boolean) : AutoCloseable {
        var pinned by mutableStateOf(false)
        var busy = false
        var videoMounts = 0
        val presses = mutableListOf<Pair<Float, Float>>()
        private var frameTimeNs = System.nanoTime()
        private val scene = ImageComposeScene(1280, 800, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                SessionControlDeck(
                    visible = true, snapshot = fineControlFixture(), loading = false, errorMessage = null,
                    watchOnly = false, onRefresh = {}, onDismiss = {}, onDisconnect = {}, onInvokeAction = {},
                    fullScreen = true, sessionInputAvailable = true,
                    windowsPinned = pinned, onWindowsPinnedChange = { pinned = it },
                    onWindowsDockingTransitionChange = { busy = it }, reduceMotion = reduceMotion,
                    nativeVideo = NativeDeckVideo(
                        enabled = true, changing = false, live = true, connected = true, error = null,
                        width = 1920, height = 1080, touchMode = false, audioSupported = false, audioEnabled = false,
                        onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {},
                        surface = {
                            DisposableEffect(Unit) {
                                videoMounts++
                                onDispose { }
                            }
                            Box(
                                Modifier.fillMaxSize().sessionVideoMouseInput(
                                    1920,
                                    1080,
                                    true,
                                    { _, _ -> },
                                    { x, y, _ -> presses += x to y },
                                    {},
                                    { _, _, _ -> },
                                ).semantics { contentDescription = "Moving native video" },
                            )
                        },
                    ),
                )
            }
        }
        private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        private fun named(node: SemanticsNode, name: String) =
            node.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(name) == true
        fun video() = nodes().single { named(it, "Moving native video") }.boundsInRoot
        fun panels() = nodes().filter { named(it, "Pinned Windows panel") || named(it, "Floating Windows panel") }
        fun advance(frames: Int = 1) {
            repeat(frames) {
                Snapshot.sendApplyNotifications()
                frameTimeNs += 16_000_000L
                scene.render(frameTimeNs)
            }
        }
        fun recomposeCurrentFrame() {
            repeat(3) {
                Snapshot.sendApplyNotifications()
                scene.render(frameTimeNs)
            }
        }
        fun activate(label: String) {
            nodes().single {
                (named(it, label) || it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true) &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }.config[SemanticsActions.OnClick].action!!.invoke()
        }
        fun pressVideoCenter() {
            val center = video().center
            scene.sendPointerEvent(
                PointerEventType.Press,
                center,
                type = PointerType.Mouse,
                buttons = PointerButtons(isPrimaryPressed = true),
            )
            scene.sendPointerEvent(PointerEventType.Release, center, type = PointerType.Mouse, buttons = PointerButtons())
            assertEquals(.5f, presses.last().first, .001f)
            assertEquals(.5f, presses.last().second, .001f)
        }
        override fun close() = scene.close()
    }

    @Test fun dockingRetargetsFromMidpointWithOnePanelAndCorrectLiveHitBounds() {
        Fixture(reduceMotion = false).use { fixture ->
            fixture.advance(20)
            val fullVideo = fixture.video()
            fixture.activate(l10n(Res.string.session_windows))
            fixture.advance(20)
            fixture.activate(l10n(Res.string.session_pin_windows_panel_to_left))
            fixture.advance(6)
            val midpoint = fixture.video()
            assertTrue(midpoint.left in 1f..299f, "Pin must change actual video width gradually")
            assertTrue(fixture.busy)
            assertEquals(1, fixture.panels().size)
            fixture.pressVideoCenter()
            fixture.activate(l10n(Res.string.session_unpin_windows_panel))
            fixture.recomposeCurrentFrame()
            assertEquals(midpoint.left, fixture.video().left, 1f, "Changing target at zero elapsed time cannot change actual bounds")
            val reversalFrames = List(8) {
                fixture.advance()
                fixture.video().left
            }
            assertTrue(
                reversalFrames.all { it in 0f..midpoint.left } && reversalFrames.zipWithNext().all { (before, after) -> after <= before },
                "After retargeting, each timed frame must move toward the new target; frames=$reversalFrames",
            )
            assertTrue(reversalFrames.first() > 0f, "Reversal cannot snap directly to its target")
            assertEquals(1, fixture.panels().size)
            fixture.pressVideoCenter()
            fixture.advance(20)
            assertEquals(fullVideo, fixture.video())
            assertEquals(12f, fixture.panels().single().boundsInRoot.left)
            assertFalse(fixture.busy)
            assertEquals(1, fixture.videoMounts, "Docking must keep the native decoder surface mounted")
        }
    }

    @Test fun reducedMotionDockingAndUndockingSnapWithoutIntermediateWidth() {
        Fixture(reduceMotion = true).use { fixture ->
            fixture.advance(4)
            val fullVideo = fixture.video()
            fixture.activate(l10n(Res.string.session_windows))
            fixture.advance(4)
            fixture.activate(l10n(Res.string.session_pin_windows_panel_to_left))
            fixture.advance(4)
            assertEquals(300f, fixture.video().left, 1f)
            assertFalse(fixture.busy)
            fixture.pressVideoCenter()
            fixture.activate(l10n(Res.string.session_unpin_windows_panel))
            fixture.advance(4)
            assertEquals(fullVideo, fixture.video())
            assertEquals(1, fixture.panels().size)
            assertFalse(fixture.busy)
            assertEquals(1, fixture.videoMounts)
        }
    }
}
