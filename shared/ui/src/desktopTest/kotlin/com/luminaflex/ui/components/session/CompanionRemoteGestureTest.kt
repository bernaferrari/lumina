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
            assertEquals(1, actions.size)
            assertEquals("focus_window", actions.single().type)
            assertEquals("0x123", actions.single().target)
            assertFalse(actions.single().actionId.isNullOrBlank(), "Focus requests must carry their acknowledgment ID")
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

    @Test fun workspaceSwipeAndButtonUseAdvertisedSemanticActions() {
        val actions = mutableListOf<DesktopCompanionAction>()
        val snapshot = DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            videoEnabled = false,
            workspaces = listOf(
                DesktopCompanionWorkspace(1, "One", active = false, windows = 0),
                DesktopCompanionWorkspace(2, "Two", active = true, windows = 1),
                DesktopCompanionWorkspace(3, "Three", active = false, windows = 0),
            ),
            shortcuts = listOf(
                DesktopCompanionShortcut("semantic:workspace_next", "Next workspace", ""),
                DesktopCompanionShortcut("semantic:workspace_previous", "Previous workspace", ""),
            ),
        )
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionRemotePad(snapshot, true, actions::add, bounded = true, onOverview = {})
            }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        try {
            Snapshot.sendApplyNotifications()
            scene.render()
            val switcher = nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text ->
                    text == "Workspace switcher. Swipe left or right to change workspace."
                } == true
            }
            val start = switcher.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, start, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Move, start + Offset(-80f, 0f), type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, start + Offset(-80f, 0f), type = PointerType.Touch)
            Snapshot.sendApplyNotifications()
            scene.render()
            assertEquals(listOf(DesktopCompanionAction("shortcut", "semantic:workspace_next")), actions)

            actions.clear()
            val previous = nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text -> text == "Previous workspace" } == true
            }
            val previousCentre = previous.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, previousCentre, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, previousCentre, type = PointerType.Touch)
            Snapshot.sendApplyNotifications()
            scene.render()
            assertEquals(listOf(DesktopCompanionAction("shortcut", "semantic:workspace_previous")), actions)

            actions.clear()
            val direct = nodes().single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.any { text ->
                    text == "Switch to 3 · Three"
                } == true
            }
            assertTrue(direct.boundsInRoot.width >= 48f && direct.boundsInRoot.height >= 48f)
            val directCentre = direct.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, directCentre, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, directCentre, type = PointerType.Touch)
            Snapshot.sendApplyNotifications()
            scene.render()
            assertEquals(listOf(DesktopCompanionAction("workspace", "3")), actions)
        } finally {
            scene.close()
        }
    }
}
