package com.luminaflex.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import com.luminaflex.engine.protocol.*
import com.luminaflex.ui.theme.LuminaTheme
import kotlin.test.*

/** Exercises hit testing through the centre button, not just the direction helper. */
@OptIn(ExperimentalComposeUiApi::class)
class CompanionRemoteGestureTest {
    @Test fun windowTapFocusesItsAddressAndNoDirectionalPadIsShown() {
        val actions = mutableListOf<DesktopCompanionAction>()
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = false,
            windows = listOf(DesktopCompanionWindow("0x123", "Project", "Terminal", 1, focused = false)),
        )
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionRemotePad(snapshot, true, actions::add, bounded = true, onOverview = {})
            }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            assertFalse(nodes.any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == "Select" } == true })
            val window = nodes.single { it.config.getOrNull(SemanticsProperties.StateDescription) == "Tap to focus" }
            val centre = window.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, centre, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, centre, type = PointerType.Touch)
            scene.render()
            assertEquals(listOf(DesktopCompanionAction("focus_window", "0x123")), actions)
        } finally {
            scene.close()
        }
    }

    @Test fun dividerResizesPreviewAndKeepsControlsReachable() {
        val snapshot =
            DesktopCompanionSnapshot(
                schema = 1,
                supported = true,
                videoEnabled = false,
                capabilities = listOf("remote_navigation", "focused_preview"),
            )
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) { CompanionRemotePad(snapshot, true, {}, bounded = true, onOverview = {}) }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun divider() = nodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text.startsWith("Resize preview") } ==
                true
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            val before = divider().boundsInRoot
            assertTrue(before.height >= 48f)
            val start = before.center
            scene.sendPointerEvent(PointerEventType.Press, start, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(0f, 80f), type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, start + Offset(0f, 80f), type = PointerType.Touch)
            Snapshot.sendApplyNotifications()
            scene.render()
            assertTrue(divider().boundsInRoot.top > before.top + 20f, "Dragging down gives more space to the screen")
            val select = nodes().single { it.config.getOrNull(SemanticsProperties.Text)?.any { t -> t.text == "Windows" } == true }
            assertTrue(select.boundsInRoot.bottom <= 844f)
            assertTrue(select.boundsInRoot.height >= 48f)
        } finally {
            scene.close()
        }
    }
}
